import asyncio
import sys
import types
from collections import deque
from decimal import Decimal

import pandas as pd
from external_features import DatosExternos, filas_sin_dato
from ipc_protocol import listen_java_messages, open_raw_stdin, read_request_payload
from risk_management import PositionTracker, strategy_levels
from rt_stream import apply_position_update, kline_events, strategy_candle_start
from shared_utils import (
    build_signal_line,
    emit_heartbeats,
    fetch_recent_klines,
    load_strategy_by_path,
    require_symbol,
    require_timeframe,
    setup_engine_logging,
    upsert_candle,
    vigilar_externos,
)

logger = setup_engine_logging("engine_rt")

# Compatibilidad minima para entornos Windows donde falta modulo posix.
if sys.platform == "win32":
    if "posix" not in sys.modules:
        sys.modules["posix"] = types.ModuleType("posix")


MAX_STRATEGY_ERRORS = 5


class StrategyFailure(RuntimeError):
    """La estrategia falla de forma persistente: no tiene sentido seguir reconectando."""


def _buffer_size(max_candles: int, warmup: int) -> int:
    """Tamaño del buffer: nunca menor que el calentamiento que exige la estrategia."""
    return max(max_candles, warmup)


def _build_rt_signal(
    symbol: str, action: str, timeframe: str,
    raw_close: str, row: dict, is_real: bool,
    levels: tuple[float, float] | None = None, reason: str = "SIGNAL",
    occurred_at: int | None = None,
) -> dict:
    """Construye el diccionario de señal para enviar a Java por stdout.

    Un BUY lleva el stop y el objetivo con los que Java dimensiona la posición; un SELL, el motivo
    (SIGNAL de la estrategia, STOP u TARGET si saltó una orden protectora).
    occurred_at (ms UTC): solo en una salida que pasó sin que nadie mirase; Java la cierra con esa fecha.
    """
    signal = {
        "symbol": symbol,
        "action": action,
        "timeframe": timeframe,
        "price": str(Decimal(raw_close)),
        "timestamp": int(row["timestamp"]),
        "is_real": is_real,
        "reason": reason,
    }
    if levels is not None:
        signal["stop_loss"] = str(Decimal(str(levels[0])))
        signal["take_profit"] = str(Decimal(str(levels[1])))
    if occurred_at is not None:
        signal["occurred_at"] = occurred_at
    return signal


async def run_symbol(
    symbol: str,
    timeframe: str,
    strategy_path: str,
    capital: float,
    risk_per_trade: float,
    is_real: bool,
    max_candles: int = 100,
    open_position: dict | None = None,
    watched: dict[str, int] | None = None,
    updates: dict[str, dict] | None = None,
    datos: DatosExternos | None = None,
) -> None:
    """Procesa stream kline de un simbolo y emite senales al runtime Java.

    La estrategia se evalúa con la vela cerrada, como en el backtest.

    open_position: stop y objetivo de la posición que Java ya tiene abierta en este símbolo (al
    reanudar tras un reinicio), para no dejarla sin protección.
    """
    logger.info("Iniciando stream para %s en %s", symbol, timeframe)
    strategy = load_strategy_by_path(strategy_path, capital, risk_per_trade)
    min_candles = strategy.get_warmup_period()
    buffer_len = _buffer_size(max_candles, min_candles)
    buffer: deque = deque(maxlen=buffer_len)
    last_signal: tuple[int, str] | None = None
    consecutive_errors = 0
    tracker = PositionTracker(open_position)
    if watched is None:
        watched = {}
    datos = datos or DatosExternos()

    def emit_exit(price: float, reason: str, timestamp: int, candle_start: int,
                  occurred_at: int | None = None) -> None:
        """Cierra la posición abierta por stop u objetivo y se lo cuenta a Java.

        timestamp: cuándo saltó; candle_start: vela de la estrategia en la que ya no se reentra.
        """
        nonlocal last_signal
        exit_action = "COVER" if tracker.side == "short" else "SELL"
        tracker.close(stopped_at=candle_start)
        signal = _build_rt_signal(symbol, exit_action, timeframe, str(price), {"timestamp": timestamp},
                                  is_real, reason=reason, occurred_at=occurred_at)
        last_signal = (candle_start, exit_action)
        print(build_signal_line(signal), flush=True)
        logger.info("SEÑAL ENVIADA: %s (%s) para %s a precio %s", exit_action, reason, symbol, price)

    async for event in kline_events(symbol, timeframe, buffer, buffer_len, fetch_recent_klines, watched):
        k = event.k
        try:
            open_time = int(k["t"])

            apply_position_update(symbol, tracker, updates, buffer, open_time)

            # Lo que pasó sin mirar: el stop vive en el exchange, así que si se tocó ya está vendido.
            # En real eso lo dice el exchange, no estas velas.
            hit = None if is_real else tracker.first_missed_stop(event.missed)
            if hit is not None:
                price, minute = hit
                logger.warning("[%s] El stop se tocó sin que nadie mirase (minuto %s)", symbol, minute)
                emit_exit(price, "STOP", minute, strategy_candle_start(buffer, open_time, minute),
                          occurred_at=minute)

            # Binance devuelve precios como strings — float para operaciones pandas/numpy.
            # La clave del precio de cierre original se preserva para emitir la señal
            # con precisión total (Decimal) sin depender del redondeo de float64.
            raw_close: str = k["c"]

            # Todo mensaje actualiza el buffer; la estrategia solo se evalúa al cierre.
            upsert_candle(buffer, {
                "timestamp": open_time,
                "open": float(k["o"]),
                "high": float(k["h"]),
                "low": float(k["l"]),
                "close": float(k["c"]),
                "volume": float(k["v"]),
            })

            # Stop y objetivo se vigilan en cada mensaje, no solo al evaluar la estrategia.
            spike = tracker.new_extremes(open_time, float(k["h"]), float(k["l"]))
            protective = tracker.protective_exit(
                float(raw_close), target_allowed=is_real or event.caught_up,
                spike=(None, None) if is_real else spike)  # en real los picos los ve el exchange
            if protective is not None:
                candle_start = int(buffer[-1]["timestamp"])
                emit_exit(protective[0], protective[1], candle_start, candle_start)
                continue

            if not event.caught_up:
                continue

            # Si cerró una vela sin verla, se vuelve a valorar una vez con el precio actual.
            evaluate = event.lost_close or bool(k["x"])
            if len(buffer) < min_candles or not evaluate:
                continue

            try:
                df = datos.enriquecer(strategy, pd.DataFrame(list(buffer)), symbol, timeframe)
                row = df.iloc[-1]
                # Como en el backtest, sin dato no se abre nada; se filtra antes del tracker para que no dé
                # por abierta una posición que no se ha pedido. Las salidas se evalúan igual.
                sin_dato = filas_sin_dato(strategy, df)
                puede_abrir = sin_dato is None or not sin_dato[-1]

                shorts = bool(getattr(strategy, "allow_short", False))
                actions = tracker.actions(
                    open_time,
                    puede_abrir and bool(strategy.should_buy(row)),
                    bool(strategy.should_sell(row)),
                    puede_abrir and shorts and bool(strategy.should_short(row)),
                    shorts and bool(strategy.should_cover(row)),
                )
                consecutive_errors = 0
            except Exception:
                # Un bug de la estrategia no es una caída de red: reconectar no lo arregla.
                consecutive_errors += 1
                logger.exception("Error de estrategia en %s (%d/%d)",
                                 symbol, consecutive_errors, MAX_STRATEGY_ERRORS)
                if consecutive_errors >= MAX_STRATEGY_ERRORS:
                    raise StrategyFailure(f"{symbol}: {consecutive_errors} errores seguidos") from None
                continue

            for action in actions:
                levels = None
                if action in ("BUY", "SHORT"):
                    levels = strategy_levels(strategy, float(raw_close), row, short=action == "SHORT")
                    if levels is None:
                        logger.warning("%s de %s descartado: la estrategia no dio un stop válido "
                                       "(al otro lado de la entrada); sin stop no se puede acotar el riesgo",
                                       action, symbol)
                        continue
                # Una señal por vela y acción aunque lleguen varios ticks de la misma vela.
                candle_ts = int(buffer[-1]["timestamp"])  # del buffer: la fila del DataFrame es float64
                if (candle_ts, action) == last_signal:
                    continue
                last_signal = (candle_ts, action)
                if levels is not None:
                    tracker.open(*levels, side="short" if action == "SHORT" else "long")
                else:
                    tracker.close()
                signal = _build_rt_signal(symbol, action, timeframe, raw_close, buffer[-1], is_real, levels)
                print(build_signal_line(signal), flush=True)
                logger.info("SEÑAL ENVIADA: %s para %s a precio %s", action, symbol, raw_close)
        except StrategyFailure:
            raise  # el proceso debe terminar con código != 0 para que Java lo supervise
        except Exception:
            logger.exception("Error procesando una vela de %s; se sigue con la siguiente", symbol)


def main() -> None:
    """Punto de entrada: recibe configuracion IPC y arranca tareas async."""
    logger.info("Motor Python RT iniciado. Esperando configuracion de Java...")
    try:
        stdin = open_raw_stdin()
        payload = read_request_payload(stdin)
        # stdin se queda abierto: por él llegan los avisos de Java (posiciones y datos externos nuevos).
        updates: dict[str, dict] = {}
        datos = DatosExternos(payload.get("external_data"))
        listen_java_messages(stdin, updates, datos.anadir)
        logger.info("Configuracion recibida para %d simbolos", len(payload.get("symbols", [])))
        
        asyncio.run(run_all(
            symbols=[require_symbol(s) for s in payload["symbols"]],
            timeframe=require_timeframe(payload["timeframe"]),
            strategy_path=payload["strategy_path"],
            capital=payload.get("capital", 1000),
            risk_per_trade=payload.get("risk_per_trade", 0.02),
            is_real=payload.get("is_real", False),
            open_positions=payload.get("open_positions") or {},
            watched_until=payload.get("watched_until") or {},
            last_stops=payload.get("last_stops") or {},
            updates=updates,
            datos=datos,
        ))
    except Exception as e:
        logger.critical("Fallo catastrofico en el motor: %s", str(e), exc_info=True)
        sys.exit(1)

async def run_all(
    symbols: list[str],
    timeframe: str,
    strategy_path: str,
    capital: float,
    risk_per_trade: float,
    is_real: bool,
    open_positions: dict | None = None,
    watched_until: dict | None = None,
    last_stops: dict | None = None,
    updates: dict | None = None,
    datos: DatosExternos | None = None,
) -> None:
    """Lanza un task por simbolo y mantiene el proceso vivo mientras haya streams."""
    datos = datos or DatosExternos()  # uno para todas las monedas: los avisos de Java llegan a todas
    sin_externos = vigilar_externos(
        datos, load_strategy_by_path(strategy_path, capital, risk_per_trade), symbols, logger)
    sin_externos()  # una serie mal escrita o una moneda sin funding paran el motor antes de abrir los streams
    # Lo comparten los streams, que la actualizan, y el latido, que se la cuenta a Java.
    watched = {symbol: int(ms) for symbol, ms in (watched_until or {}).items()}
    # Aviso inicial: cuándo saltó el último stop. setdefault: un aviso ya llegado por stdin es más nuevo.
    updates = {} if updates is None else updates
    for symbol, stopped_at in (last_stops or {}).items():
        updates.setdefault(symbol, {"symbol": symbol, "position": (open_positions or {}).get(symbol),
                                    "stopped_at": int(stopped_at)})
    tasks = [
        run_symbol(
            sym,
            timeframe,
            strategy_path,
            capital,
            risk_per_trade,
            is_real,
            open_position=(open_positions or {}).get(sym),
            watched=watched,
            updates=updates,
            datos=datos,
        )
        for sym in symbols
    ]
    # Heartbeat de liveness: mantiene vivo el canal RT aunque no haya señales.
    tasks.append(emit_heartbeats(watched, sin_externos))
    await asyncio.gather(*tasks)

if __name__ == "__main__":
    main()
