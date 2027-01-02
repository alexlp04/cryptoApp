"""replay_check.py — ¿hace el motor en tiempo real las mismas operaciones que el backtest?

Pasa velas históricas por el motor RT clásico (engine_rt.run_symbol, el código real) como si llegasen
por el WebSocket, y compara las señales que emite con las operaciones del backtest sobre las mismas velas.

Cada vela llega como una trayectoria de precios (apertura, extremo adverso, extremo favorable, cierre) con
muchos mensajes por tramo, porque el motor vigila stop y objetivo en cada mensaje: con un solo mensaje por
vela el stop nunca se tocaría. La trayectoria es una aproximación; lo que se mide es la diferencia de
lógica y de ventana de indicadores, no el orden real de los ticks.

Con una estrategia con EXTERNAL_DATA, --externos da los datos (CSV nombre,moneda,fecha,valor y, si está,
visto_en; admite .gz) que ven los dos lados.

Uso:  python replay_check.py estrategia.py velas.csv [--candles-to-replay N] [--window N]
                             [--externos datos.csv] [--symbol BTCEUR]
"""
from __future__ import annotations

import argparse
import asyncio
import contextlib
import io
import itertools
import json
import sys
from typing import Any
from unittest import mock

import numpy as np
import pandas as pd
from external_features import DatosExternos, series_de
from shared_utils import INTERVAL_MS, require_symbol

STEPS_PER_LEG = 12  # mensajes por tramo de la trayectoria de una vela


class _Done(Exception):
    """Fin del replay: se acabaron las velas y el motor intentaría reconectar."""


def _path(candle: dict, adverse_low_first: bool) -> list[float]:
    """Precios de una vela: apertura -> extremo adverso -> extremo favorable -> cierre."""
    o, h, low, c = candle["open"], candle["high"], candle["low"], candle["close"]
    corners = [o, low, h, c] if adverse_low_first else [o, h, low, c]
    points: list[float] = []
    for a, b in itertools.pairwise(corners):
        points.extend(np.linspace(a, b, STEPS_PER_LEG, endpoint=False))
    return [*points, c]


class _ReplayStream:
    """WebSocket falso: sirve las velas de una en una, eligiendo el tramo adverso según la posición abierta."""

    def __init__(self, candles: list[dict], out: io.StringIO, closed: list[dict]):
        self._candles, self._out = candles, out
        self._closed = closed  # lo que daría el REST: crece con cada vela que termina

    def _open_side(self) -> str | None:
        side = None
        for line in self._out.getvalue().splitlines():
            if line.startswith("SIGNAL"):
                action = json.loads(line.split("\t", 1)[1])["action"]
                side = {"BUY": "long", "SHORT": "short"}.get(action)
        return side

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc):
        return False

    def __aiter__(self):
        return self._messages()

    async def _messages(self):
        for candle in self._candles:
            prices = _path(candle, adverse_low_first=self._open_side() != "short")
            high = low = prices[0]
            for i, price in enumerate(prices):
                high, low = max(high, price), min(low, price)
                last = i == len(prices) - 1
                yield json.dumps({"k": {
                    "t": candle["timestamp"], "T": candle["timestamp"] + 1, "o": str(candle["open"]),
                    "h": str(candle["high"] if last else high), "l": str(candle["low"] if last else low),
                    "c": str(price), "v": str(candle["volume"]), "x": last}})
            self._closed.append(candle)


def _timeframe(df: pd.DataFrame) -> str:
    """Intervalo de Binance de las velas: la diferencia más habitual entre sus timestamps."""
    step = df["timestamp"].diff().median()
    for timeframe, ms in INTERVAL_MS.items():
        if ms == step:
            return timeframe
    raise ValueError(f"Las velas van cada {step:.0f} ms, que no es un intervalo de Binance")


def leer_externos(fichero: str | None) -> DatosExternos:
    """Los datos externos de un CSV (o .csv.gz). Sin visto_en hay una sola versión por día, como en el banco."""
    if fichero is None:
        return DatosExternos()
    tabla = pd.read_csv(fichero, keep_default_na=False)  # moneda vacía en las series comunes, no NaN
    if "visto_en" not in tabla:
        tabla["visto_en"] = 0
    tabla["fecha"] = pd.to_datetime(tabla["fecha"]).dt.strftime("%Y-%m-%d")
    return DatosExternos(tabla.to_dict("list"))


def _rt_events(strategy_rt, seed: list[dict], candles: list[dict], window: int, timeframe: str,
               ai_model=None, datos: DatosExternos | None = None, symbol: str = "TESTUSDT") -> list[dict]:
    """Señales que emite el motor RT al recibir `candles` tras sembrar su buffer con `seed`.

    window es el max_candles del motor; el buffer real es max(window, get_warmup_period() de la estrategia).
    Con ai_model se usa engine_ai_rt (el modelo ya cargado); sin él, engine_rt.
    """
    import engine_ai_rt
    import engine_rt
    import rt_stream
    import shared_utils

    engine = engine_ai_rt if ai_model is not None else engine_rt
    out = io.StringIO()
    closed = list(seed)

    async def stop(*_):
        raise _Done

    async def run() -> None:
        with contextlib.suppress(_Done):
            if ai_model is not None:
                await engine.run_symbol(symbol, timeframe, "x.py", "stub", 10_000.0, 0.01, False,
                                        max_candles=window, datos=datos)
            else:
                await engine.run_symbol(symbol, timeframe, "x.py", 10_000.0, 0.01, False,
                                        max_candles=window, datos=datos)

    patches: list[Any] = [
        mock.patch.object(engine, "load_strategy_by_path", lambda *a, **k: strategy_rt),
        mock.patch.object(engine, "fetch_recent_klines", lambda symbol, tf, limit: closed[-limit:]),
        mock.patch.object(rt_stream.websockets, "connect", lambda url: _ReplayStream(candles, out, closed)),
        # Si al CSV le falta una vela el motor se pone al día: sin salir a Binance y sin esperar de verdad.
        mock.patch.object(shared_utils, "fetch_klines_since", lambda *a, **k: []),
        mock.patch.object(rt_stream, "CATCH_UP_RETRY_SECONDS", 0.0),
        mock.patch.object(asyncio, "sleep", stop),
    ]
    if ai_model is not None:
        patches.append(mock.patch.object(engine, "load_model", lambda *a, **k: (ai_model[0], "ml_standard", ai_model[1])))
    with contextlib.redirect_stdout(out), contextlib.ExitStack() as stack:
        for patch in patches:
            stack.enter_context(patch)
        asyncio.run(run())
    signals = [json.loads(ln.split("\t", 1)[1]) for ln in out.getvalue().splitlines() if ln.startswith("SIGNAL")]
    return [{**s, "price": float(s["price"])} for s in signals]  # el motor emite el precio como texto


def _backtest_events(strategy_bt, df: pd.DataFrame, timeframe: str, ai_model=None,
                     datos: DatosExternos | None = None, symbol: str = "TESTUSDT") -> list[dict]:
    """Operaciones del backtest (clásico o, con ai_model=(modelo, clases), con predicciones del modelo)."""
    events: list[dict] = []

    def on_trade(side: str, price: float, timestamp: int, pnl: float | None, cap: float | None) -> None:
        events.append({"action": side, "timestamp": timestamp, "price": price})

    if ai_model is not None:
        from backtest_engine import run_backtest_with_predictions
        from engine_backtest import _generar_predicciones, _holds_on_neutral

        model, label_classes = ai_model
        enriched = (datos or DatosExternos()).enriquecer(
            strategy_bt, df.copy(), symbol, timeframe).reset_index(drop=True)
        preds = _generar_predicciones(model, "ml_standard", strategy_bt, enriched, label_classes)
        run_backtest_with_predictions(strategy_bt, enriched, preds, symbol, fee_rate=0.0, slippage=0.0,
                                      hold_on_neutral=_holds_on_neutral(model, label_classes), on_trade=on_trade)
        return events

    import csv
    import tempfile

    from backtest_engine import run_backtest

    # run_backtest no expone on_trade: se captura escribiendo los trades a un CSV temporal
    with tempfile.TemporaryDirectory() as tmp:
        run_backtest(strategy_bt, df.copy(), symbol, carpeta_estrategia=tmp, timeframe=timeframe,
                     escribir_trades=True, fee_rate=0.0, slippage=0.0, datos=datos)
        try:
            with open(f"{tmp}/{symbol}-{timeframe}-trades_backtest.csv", newline="", encoding="utf-8") as fh:
                events = [{"action": r["side"], "timestamp": int(float(r["timestamp"])), "price": float(r["price"])}
                          for r in csv.DictReader(fh)]
        except FileNotFoundError:
            pass  # sin operaciones no hay CSV
    return events


def replay_vs_backtest(make_strategy, df: pd.DataFrame, window: int, candles: int = 1000, ai_model=None,
                       datos: DatosExternos | None = None, symbol: str = "TESTUSDT") -> dict:
    """Compara las operaciones del motor RT con las del backtest sobre las últimas `candles` velas de df.

    make_strategy: función sin argumentos que devuelve una estrategia nueva (cada lado necesita la suya).
    El backtest recibe `window` velas de calentamiento más las del replay, como el buffer sembrado del RT.
    ai_model: (modelo, label_classes) para comparar el motor RT con IA contra el backtest con predicciones.
    datos: los datos externos que ven los dos lados; symbol: de él sale la moneda del funding.
    """
    df = df.reset_index(drop=True)
    candles = min(candles, len(df) - window)
    if candles <= 0:
        raise ValueError(f"Hacen falta más de {window} velas")
    start = len(df) - candles
    seed = df.iloc[start - window: start].to_dict("records")
    replay = df.iloc[start:].to_dict("records")

    timeframe = _timeframe(df)
    backtest = _backtest_events(make_strategy(), df.iloc[start - window:], timeframe, ai_model, datos, symbol)
    rt = _rt_events(make_strategy(), seed, replay, window, timeframe, ai_model, datos, symbol)

    # Se compara desde la primera apertura del backtest en el tramo del replay: el RT arranca sin posición.
    first_ts = int(df.iloc[start]["timestamp"])
    opens = [e for e in backtest if e["timestamp"] >= first_ts and e["action"] in ("BUY", "SHORT")]
    t0 = opens[0]["timestamp"] if opens else None
    backtest = [e for e in backtest if t0 is not None and e["timestamp"] >= t0]
    rt = [e for e in rt if t0 is not None and e["timestamp"] >= t0]

    bt_keys = {(e["action"], e["timestamp"]): e for e in backtest}
    rt_keys = {(e["action"], e["timestamp"]): e for e in rt}
    matched = [k for k in bt_keys if k in rt_keys]
    price_dev = [abs(bt_keys[k]["price"] - rt_keys[k]["price"]) / bt_keys[k]["price"] for k in matched]
    return {
        "window": window, "candles": candles, "backtest": len(backtest), "rt": len(rt), "matched": len(matched),
        "matched_keys": sorted(matched, key=lambda k: k[1]),
        "only_backtest": sorted(set(bt_keys) - set(rt_keys), key=lambda k: k[1]),
        "only_rt": sorted(set(rt_keys) - set(bt_keys), key=lambda k: k[1]),
        "max_price_dev": max(price_dev, default=0.0),
        "mean_price_dev": float(np.mean(price_dev)) if price_dev else 0.0,
    }


def format_report(r: dict) -> str:
    lines = [(f"Replay de {r['candles']} velas (ventana RT {r['window']}): backtest {r['backtest']} señales, "
              f"motor RT {r['rt']}, coinciden {r['matched']}")]
    if r["backtest"] == 0:
        lines.append("  Sin operaciones que comparar en el tramo.")
    for title, keys in (("solo en el backtest", r["only_backtest"]), ("solo en el motor RT", r["only_rt"])):
        if keys:
            lines.append(f"  {title} ({len(keys)}): " + ", ".join(f"{a}@{t}" for a, t in keys[:8])
                         + (" ..." if len(keys) > 8 else ""))
    if r["matched"]:
        lines.append(f"  desviación de precio en las coincidentes: media {r['mean_price_dev']:.4%}, "
                     f"máxima {r['max_price_dev']:.4%}")
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("strategy")
    parser.add_argument("candles", help="CSV con timestamp,open,high,low,close,volume")
    parser.add_argument("--candles-to-replay", type=int, default=1000)
    parser.add_argument("--window", type=int)
    parser.add_argument("--externos", help="CSV con nombre,moneda,fecha,valor[,visto_en]")
    parser.add_argument("--symbol", type=require_symbol, default="TESTUSDT")
    args = parser.parse_args()

    from engine_rt import _buffer_size
    from shared_utils import load_strategy_by_path

    def make():
        return load_strategy_by_path(args.strategy)

    if series_de(make()) and not args.externos:
        parser.error("la estrategia usa datos externos: pásalos con --externos")
    window = args.window or _buffer_size(100, make().get_warmup_period())
    result = replay_vs_backtest(make, pd.read_csv(args.candles), window, args.candles_to_replay,
                                datos=leer_externos(args.externos), symbol=args.symbol)
    print(format_report(result))
    sys.exit(0 if not (result["only_backtest"] or result["only_rt"]) else 1)


if __name__ == "__main__":
    main()
