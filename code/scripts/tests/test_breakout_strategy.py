"""test_breakout_strategy.py — Señales, niveles y ventana de la estrategia de ruptura de máximos."""
from __future__ import annotations

import re
from pathlib import Path

import numpy as np
import pandas as pd
import pytest
from backtest_engine import run_backtest
from consistency_check import check_consistency
from shared_utils import INTERVAL_MS
from strategies.BreakoutStrategy import BreakoutStrategy


def _velas(closes) -> pd.DataFrame:
    c = np.asarray(closes, dtype=float)
    return pd.DataFrame({
        "timestamp": 1_700_000_000_000 + np.arange(len(c)) * INTERVAL_MS["12h"],
        "open": c, "high": c + 1, "low": c - 1, "close": c, "volume": 1.0,
    })


def _ultima(closes) -> tuple[BreakoutStrategy, dict]:
    s = BreakoutStrategy()
    return s, s.populate_indicators(_velas(closes)).iloc[-1].to_dict()


def test_compra_solo_al_cerrar_por_encima_del_maximo_previo():
    # máximo previo = 101; su propio máximo (el de la vela actual) no cuenta
    s, row = _ultima([100.0] * 60 + [101.5])
    assert s.should_buy(row) and not s.should_sell(row)

    s, row = _ultima([100.0] * 60 + [100.9])
    assert not s.should_buy(row)


def test_vende_al_cerrar_por_debajo_del_minimo_de_la_ventana_corta():
    s, row = _ultima([100.0] * 60 + [98.5])
    assert s.should_sell(row) and not s.should_buy(row)


def test_sin_historia_suficiente_no_hay_senales():
    s, row = _ultima([100.0] * 10 + [150.0])
    assert not s.should_buy(row) and not s.should_sell(row)


def test_el_stop_son_tres_atr_diarios_y_siempre_valido():
    s, row = _ultima([100.0] * 60 + [101.5])
    assert s.get_stop_loss(101.5, row) == pytest.approx(101.5 - 3 * row["atr_daily"])
    assert row["atr_daily"] == pytest.approx(2.0 * 2 ** 0.5, rel=0.05)  # velas con un rango de 2
    assert s.get_stop_loss(100.0, {"atr_daily": 1_000.0}) == 5.0  # volatilidad absurda: nunca negativo


def test_el_modelo_recibe_distancias_y_no_precios():
    rng = np.random.default_rng(3)
    df = _velas(100 * np.exp(np.cumsum(rng.normal(0.001, 0.02, 200))))
    caro = df.assign(**{c: df[c] * 10 for c in ("open", "high", "low", "close")})
    s = BreakoutStrategy()
    normal, por_diez = s.populate_indicators(df), s.populate_indicators(caro)

    columnas = s.get_feature_columns(normal)

    assert columnas == ["dist_entrada", "dist_salida", "atr_pct"]
    pd.testing.assert_frame_equal(normal[columnas], por_diez[columnas])
    fila = normal.iloc[-1]
    assert fila["dist_entrada"] == pytest.approx(fila["close"] / fila["entry_high"] - 1)
    assert fila["dist_salida"] == pytest.approx(fila["close"] / fila["exit_low"] - 1)
    assert fila["atr_pct"] == pytest.approx(fila["atr_daily"] / fila["close"])
    # los modelos ya entrenados piden las columnas de antes: tienen que seguir ahí
    assert {"atr_daily", "entry_high", "exit_low"} <= set(normal.columns)


def test_en_vivo_ve_lo_mismo_que_en_el_backtest():
    rng = np.random.default_rng(5)
    df = _velas(100 * np.exp(np.cumsum(rng.normal(0.001, 0.02, 600))))

    r = check_consistency(BreakoutStrategy(), df, window=100, samples=60)

    for part in (r["lookahead"], r["buffer"]):
        assert not (part["columns"] or part["signals"] or part["levels"] or part["not_computable"])


def test_un_tramo_de_tendencia_se_captura_y_la_salida_es_por_minimos():
    subida = np.concatenate([np.full(60, 100.0), np.linspace(101, 200, 60), np.linspace(199, 150, 40)])
    _, stats = run_backtest(BreakoutStrategy(10_000, 0.02), _velas(subida), "BTCUSDT")
    assert stats["op_totales"] == 1 and stats["retorno_acumulado"] > 0


def test_los_timeframes_de_java_duran_lo_mismo_que_en_python():
    java = (Path(__file__).resolve().parents[2] / "backendBotTrading/src/main/java/com/bottrading/market/domain"
            / "Timeframe.java").read_text(encoding="utf-8")
    tabla = {c: int(ms.replace("_", "")) for c, ms in re.findall(r'\("(\w+)", ([\d_]+)L,', java)}

    assert "12h" in tabla
    assert tabla == {c: INTERVAL_MS[c] for c in tabla}
