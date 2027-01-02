"""rt_stream.py — conexión al stream de velas de Binance con reconexión, sembrado y detección de huecos.

Lo comparten el motor RT clásico y el de IA. Se ocupa de lo que falla en la red; las decisiones de trading
quedan en cada motor. Qué cubre:
  - reconexión con backoff (1 s al principio, tope 5 min) que se reinicia al recibir datos válidos,
  - ponerse al día al conectar, al reconectar y si falta el cierre de la vela anterior: sembrar el buffer por REST
    y, si hay hora vigilada, pedir las velas de 1 minuto desde ella. Si algo falla queda pendiente y se reintenta;
    mientras, la hora vigilada no avanza,
  - silencio: un stream conectado que no manda nada en STALE_AFTER_SECONDS se da por muerto y se reconecta con la
    espera inicial (un par sin movimiento no es un fallo de red; no conectar a tiempo sí lo es),
  - mensajes que no son velas, JSON roto o velas fuera de orden se descartan sin reconectar.
"""
from __future__ import annotations

import asyncio
import json
import logging
import time
from collections.abc import AsyncIterator
from dataclasses import dataclass, field
from typing import Any

import shared_utils
import websockets
from shared_utils import seed_buffer

logger = logging.getLogger(__name__)

INITIAL_RETRY_DELAY = 1.0
MAX_RETRY_DELAY = 300.0
#: Un kline llega cada ~2 s en cualquier par líquido; dos minutos sin nada es un stream muerto.
STALE_AFTER_SECONDS = 120.0
#: Separación mínima entre intentos de ponerse al día.
CATCH_UP_RETRY_SECONDS = 30.0
_KLINE_KEYS = ("t", "o", "h", "l", "c", "v", "x")


@dataclass
class KlineEvent:
    """Un mensaje de vela válido.

    missed: velas de 1 minuto que nadie vigiló (para revisar si en ellas saltó el stop de una posición abierta).
    lost_close: alguna vela de la estrategia terminó después de la hora vigilada sin que llegara su cierre.
    Las dos se entregan una sola vez, en el primer mensaje al día.
    caught_up: False mientras el buffer o lo que pasó sin mirar están pendientes: no se puede evaluar.
    """

    data: dict[str, Any]
    k: dict[str, Any]
    missed: list[dict] = field(default_factory=list)
    lost_close: bool = False
    caught_up: bool = True


def _parse(msg: str | bytes) -> tuple[dict, dict] | None:
    """(mensaje, kline) si es una vela completa; None si no (errores de Binance, JSON roto, campos que faltan)."""
    try:
        data = json.loads(msg)
    except ValueError:
        logger.warning("Mensaje del stream que no es JSON; se descarta: %.80r", msg)
        return None
    k = data.get("k") if isinstance(data, dict) else None
    if not isinstance(k, dict):
        return None  # respuestas de suscripción, errores del servidor...
    if any(key not in k for key in _KLINE_KEYS):
        logger.warning("Vela incompleta del stream; se descarta: %.80r", k)
        return None
    return data, k


def _watched_time(data: dict, k: dict, timeframe: str) -> int:
    """Hasta cuándo queda vigilado el precio con este mensaje: su hora y, si cierra la vela, como poco su final."""
    hour = int(data.get("E") or k["t"])
    if k["x"]:
        hour = max(hour, int(k["t"]) + shared_utils.INTERVAL_MS.get(timeframe, 0))
    return hour


def strategy_candle_start(buffer: Any, open_time: int, timestamp: int) -> int:
    """Inicio de la vela de la estrategia que contiene `timestamp`: la que está en curso o una del buffer."""
    starts = [open_time, *(candle["timestamp"] for candle in buffer)]
    return max((start for start in starts if start <= timestamp), default=timestamp)


def apply_position_update(
    symbol: str, tracker: Any, updates: dict[str, dict] | None, buffer: Any, open_time: int,
) -> None:
    """Pasa al tracker el último aviso de Java sobre `symbol`, si ha llegado alguno."""
    update = updates.pop(symbol, None) if updates is not None else None
    if update is None:
        return
    was_open = tracker.is_open
    stopped_at = update.get("stopped_at")
    candle = None if stopped_at is None else strategy_candle_start(buffer, open_time, stopped_at)
    tracker.sync(update.get("position"), candle)
    if was_open and not tracker.is_open:
        logger.info("[%s] Java dice que no hay posición abierta; se da por cerrada", symbol)


def _has_last_closed_candle(buffer: Any, timeframe: str, open_time: int) -> bool:
    """True si el buffer llega hasta la última vela cerrada antes de la del mensaje.

    Los huecos de en medio no cuentan: vienen en el histórico de Binance y reintentar no los arregla. Con un buffer
    igual de al día que Binance se opera.
    """
    step = shared_utils.INTERVAL_MS.get(timeframe)
    if not buffer or step is None:
        return True  # sin histórico no hay vela que esperar; el calentamiento ya impide operar
    return buffer[-1]["timestamp"] >= open_time - step


async def _unwatched_minutes(symbol: str, since: int | None) -> list[dict] | None:
    """Velas de 1 minuto desde la hora vigilada (ninguna si no la hay), o None si el REST falló."""
    if since is None:
        return []
    try:
        # shortcut: el primer minuto contiene la hora vigilada, así que puede traer segundos ya vigilados o
        # anteriores a la entrada; si eso da stops falsos, revisar esa parte con velas de 1 segundo.
        return await asyncio.to_thread(shared_utils.fetch_klines_since, symbol, since)
    except Exception:
        logger.exception("[%s] No se pudieron pedir las velas de 1 minuto sin vigilar", symbol)
        return None


async def kline_events(
    symbol: str, timeframe: str, buffer: Any, seed_limit: int, fetch: Any, watched: dict[str, int],
) -> AsyncIterator[KlineEvent]:
    """Genera los mensajes de vela de `symbol` para siempre, reconectando solo y sembrando el buffer.

    En `watched[symbol]` apunta hasta cuándo se ha vigilado el precio, cuando el motor ya ha procesado el mensaje."""
    url = f"{shared_utils.WS_BASE_URL}/{symbol.lower().replace('/', '')}@kline_{timeframe}"
    step = shared_utils.INTERVAL_MS.get(timeframe)
    retry_delay = INITIAL_RETRY_DELAY
    last_open_time: int | None = None  # vela del último mensaje; sobrevive a las reconexiones
    closed_open_time: int | None = None  # última vela de la que llegó el cierre

    while True:
        silent = False  # conectado pero sin mensajes: no es un fallo de red, no alarga la espera
        try:
            async with websockets.connect(url) as ws:
                logger.info("Conectado a WebSocket de Binance para %s", symbol)
                seeded = await seed_buffer(buffer, symbol, timeframe, seed_limit, fetch)
                seeded_at = time.monotonic()
                pending = True  # falta ponerse al día
                first_message = True
                messages = ws.__aiter__()
                while True:
                    try:
                        msg = await asyncio.wait_for(messages.__anext__(), STALE_AFTER_SECONDS)
                    except StopAsyncIteration:
                        break  # cierre ordenado del servidor (Binance corta cada 24 h)
                    except TimeoutError:
                        silent = True
                        break
                    parsed = _parse(msg)
                    if parsed is None:
                        continue
                    data, k = parsed
                    open_time = int(k["t"])
                    if last_open_time is not None and open_time < last_open_time:
                        continue  # mensaje retrasado de una vela anterior
                    retry_delay = INITIAL_RETRY_DELAY  # el backoff solo se reinicia con datos válidos
                    # Cambiar de vela sin haber visto el cierre de la anterior (mensaje perdido o velas saltadas)
                    # deja el mismo hueco que un corte.
                    jumped = (not first_message and step is not None and open_time != last_open_time
                              and closed_open_time != open_time - step)
                    if jumped:
                        logger.warning("[%s] Falta el cierre de la vela anterior; se vuelve a poner al día", symbol)
                        pending = True
                    last_open_time = open_time
                    if k["x"]:
                        closed_open_time = open_time
                    missed: list[dict] = []
                    lost_close = False
                    if pending:
                        # shortcut: con el REST caído, cada intento retiene los mensajes mientras reintenta (no se
                        # pierden); si retrasa demasiado el stop, sembrar en una tarea aparte.
                        retry = jumped or time.monotonic() - seeded_at >= CATCH_UP_RETRY_SECONDS
                        if retry:
                            seeded = await seed_buffer(buffer, symbol, timeframe, seed_limit, fetch)
                            seeded_at = time.monotonic()
                        if retry or first_message:  # el primer mensaje prueba con el sembrado de la conexión
                            since = watched.get(symbol)
                            minutes = None
                            if seeded and _has_last_closed_candle(buffer, timeframe, open_time):
                                minutes = await _unwatched_minutes(symbol, since)
                            if minutes is None:
                                logger.error("[%s] Sin ponerse al día: no se opera hasta lograrlo; se reintenta "
                                             "en %.0fs", symbol, CATCH_UP_RETRY_SECONDS)
                            else:
                                pending = False
                                missed = minutes
                                lost_close = since is not None and since < open_time
                    first_message = False
                    yield KlineEvent(data, k, missed, lost_close, caught_up=not pending)
                    if not pending:
                        watched[symbol] = _watched_time(data, k, timeframe)
            if silent:
                retry_delay = INITIAL_RETRY_DELAY
                logger.warning("Stream de %s sin datos en %.0fs; reconectando", symbol, STALE_AFTER_SECONDS)
            else:
                logger.warning("Stream de %s cerrado por el servidor; reconectando en %.0fs", symbol, retry_delay)
        except websockets.ConnectionClosed as exc:
            logger.warning("Stream de %s cortado (%s); reconectando en %.0fs", symbol, exc, retry_delay)
        except OSError as exc:
            logger.warning("Sin conexión con Binance para %s (%s); reconectando en %.0fs", symbol, exc, retry_delay)
        except websockets.WebSocketException as exc:
            logger.warning("Error del WebSocket de %s (%s); reconectando en %.0fs", symbol, exc, retry_delay)
        except Exception:
            logger.exception("Error inesperado en el stream de %s; reconectando en %.0fs", symbol, retry_delay)

        await asyncio.sleep(retry_delay)
        retry_delay = min(retry_delay * 2, MAX_RETRY_DELAY)
