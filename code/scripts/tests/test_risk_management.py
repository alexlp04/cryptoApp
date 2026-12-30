"""test_risk_management.py — Dimensionado por riesgo y salidas protectoras del backtest."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest
from backtest_engine import run_backtest
from risk_management import (
    MAX_POSITION_FRACTION,
    PositionTracker,
    exceeds_open_risk,
    position_size,
    risk_amount,
    valid_stop,
)
from risk_management import protective_exit_long as _protective_exit


def test_el_tamano_arriesga_exactamente_la_fraccion_del_equity():
    units = position_size(equity=10_000, risk_fraction=0.01, entry_price=100.0, stop_price=95.0)

    assert risk_amount(units, 100.0, 95.0) == pytest.approx(100.0)  # 1 % de 10 000


def test_un_stop_mas_ajustado_permite_mas_unidades_hasta_el_tope_por_posicion():
    ancho = position_size(10_000, 0.01, 100.0, 90.0)
    estrecho = position_size(10_000, 0.01, 100.0, 99.0)

    assert estrecho > ancho
    assert estrecho * 100.0 <= 10_000 * MAX_POSITION_FRACTION + 1e-9  # el tope manda


def test_sin_stop_valido_no_se_dimensiona():
    assert position_size(10_000, 0.01, 100.0, 100.0) == 0.0
    assert position_size(10_000, 0.01, 100.0, 120.0) == 0.0
    assert position_size(10_000, 0.01, 100.0, 0.0) == 0.0
    assert position_size(0, 0.01, 100.0, 95.0) == 0.0
    assert not valid_stop(100.0, None)


def test_el_stop_salta_dentro_de_la_vela_aunque_el_cierre_se_recupere():
    # abre en 100 (stop 95); la vela 2 baja a 90 y cierra en 100
    assert _protective_exit(100.0, 101.0, 90.0, 95.0, 110.0) == (95.0, True)


def test_un_hueco_bajista_ejecuta_el_stop_a_la_apertura():
    assert _protective_exit(90.0, 92.0, 88.0, 95.0, 110.0) == (90.0, True)


def test_el_objetivo_es_una_orden_limite_sin_slippage_y_un_hueco_al_alza_mejora_el_precio():
    assert _protective_exit(100.0, 112.0, 99.0, 95.0, 110.0) == (110.0, False)
    assert _protective_exit(115.0, 118.0, 114.0, 95.0, 110.0) == (115.0, False)


def test_si_una_vela_toca_stop_y_objetivo_gana_el_stop():
    assert _protective_exit(100.0, 120.0, 90.0, 95.0, 110.0) == (95.0, True)


class _Compra:
    capital = 10_000.0
    risk_per_trade = 0.01

    def __init__(self, stop_pct=0.05, tp_pct=0.10):
        self._stop, self._tp = stop_pct, tp_pct

    def populate_indicators(self, df):
        return df

    def should_buy(self, row):
        return row["timestamp"] == 0

    def should_sell(self, row):
        return False

    def should_close(self, row, entry_price):
        return False

    def get_stop_loss(self, entry_price, row):
        return entry_price * (1 - self._stop)

    def get_take_profit(self, entry_price, row):
        return entry_price * (1 + self._tp)


def _velas(filas):
    return pd.DataFrame([
        {"timestamp": i, "open": o, "high": h, "low": low, "close": c, "volume": 1.0}
        for i, (o, h, low, c) in enumerate(filas)
    ])


def test_una_operacion_perdedora_pierde_la_fraccion_de_riesgo_y_no_mas():
    # entra a 100 (stop 95); la segunda vela perfora el stop y cierra recuperada
    df = _velas([(100, 100, 100, 100), (100, 101, 90, 100), (100, 100, 100, 100)])

    _, stats = run_backtest(_Compra(), df, "X", fee_rate=0, slippage=0)

    assert stats["retorno_total"] == pytest.approx(-100.0)  # 1 % de 10 000
    assert stats["op_perdidas"] == 1


def test_una_operacion_ganadora_en_el_objetivo_gana_dos_veces_lo_arriesgado():
    # stop 5 %, objetivo 10 % → relación 2:1
    df = _velas([(100, 100, 100, 100), (100, 111, 99, 105), (105, 105, 105, 105)])

    _, stats = run_backtest(_Compra(), df, "X", fee_rate=0, slippage=0)

    assert stats["retorno_total"] == pytest.approx(200.0)
    assert stats["op_ganadas"] == 1


def test_una_estrategia_sin_stop_valido_no_opera():
    df = _velas([(100, 100, 100, 100), (100, 100, 100, 100)])

    trades, stats = run_backtest(_Compra(stop_pct=-0.1), df, "X", fee_rate=0, slippage=0)

    assert trades == 0 and stats["retorno_total"] == 0


def test_el_tope_por_posicion_limita_la_perdida_cuando_el_stop_es_muy_estrecho():
    # stop 0,1 %: por riesgo serían 100 000 € de posición; el tope del 25 % deja 2 500
    df = _velas([(100, 100, 100, 100), (100, 100, 99, 99.9), (100, 100, 100, 100)])

    _, stats = run_backtest(_Compra(stop_pct=0.001), df, "X", fee_rate=0, slippage=0)

    assert abs(stats["retorno_total"]) <= 2_500 * 0.001 + 1e-6
    assert np.isfinite(stats["retorno_total"])


# ── Cortos ───────────────────────────────────────────────────────────────────

def test_el_stop_de_un_corto_va_por_encima_de_la_entrada():
    assert valid_stop(100.0, 105.0, short=True)
    assert not valid_stop(100.0, 95.0, short=True)
    assert not valid_stop(100.0, 105.0)  # el mismo stop no vale para un largo


def test_un_corto_arriesga_la_misma_fraccion_del_equity():
    units = position_size(10_000, 0.01, 100.0, 105.0, short=True)

    assert risk_amount(units, 100.0, 105.0) == pytest.approx(100.0)
    assert position_size(10_000, 0.01, 100.0, 95.0, short=True) == 0.0


def test_acciones_segun_la_posicion_abierta():
    from risk_management import signal_actions

    assert signal_actions(None, buy=True, sell=False) == ["BUY"]
    assert signal_actions(None, buy=False, sell=True, short=True) == ["SHORT"]
    assert signal_actions(None, buy=False, sell=True) == []  # sin posición no hay nada que vender
    assert signal_actions("long", buy=True, sell=False) == []  # ya hay posición: no se reabre
    assert signal_actions("long", buy=False, sell=True, short=True) == ["SELL", "SHORT"]  # giro
    assert signal_actions("short", buy=True, sell=False, cover=True) == ["COVER", "BUY"]
    assert signal_actions("short", buy=True, sell=True) == []  # sin cover no se cierra


def test_el_tracker_de_un_corto_vigila_stop_arriba_y_objetivo_abajo():
    from risk_management import PositionTracker

    tracker = PositionTracker({"stop": 105.0, "take_profit": 90.0, "side": "SHORT"})

    assert tracker.side == "short"
    assert tracker.protective_exit(100.0) is None
    assert tracker.protective_exit(106.0) == (106.0, "STOP")
    assert tracker.protective_exit(88.0) == (90.0, "TARGET")


@pytest.mark.parametrize(("side", "vela", "precio"), [
    ("long", (100.0, 101.0, 94.0), 95.0),
    ("long", (90.0, 101.0, 89.0), 90.0),  # abre más allá: la apertura
    ("long", (100.0, 111.0, 99.0), None),  # el objetivo no cuenta hacia atrás
    ("long", (100.0, 111.0, 94.0), 95.0),
    ("short", (100.0, 106.0, 99.0), 105.0),
    ("short", (108.0, 109.0, 99.0), 108.0),
    ("short", (100.0, 101.0, 89.0), None),
])
def test_en_una_vela_pasada_solo_cuenta_el_stop(side, vela, precio):
    niveles = {"stop": 95.0, "take_profit": 110.0} if side == "long" else {"stop": 105.0, "take_profit": 90.0,
                                                                          "side": "SHORT"}

    assert PositionTracker(niveles).stop_hit_in_candle(*vela) == precio


def test_sin_posicion_no_hay_stop_que_mirar():
    assert PositionTracker().stop_hit_in_candle(100.0, 101.0, 1.0) is None


# ── Picos entre dos mensajes (#185) ──────────────────────────────────────────

_NIVELES = {"long": {"stop": 95.0, "take_profit": 110.0},
            "short": {"stop": 105.0, "take_profit": 90.0, "side": "SHORT"}}


def _salidas(side, mensajes):
    """Salida que da cada mensaje (vela, precio, máximo, mínimo) con la posición abierta."""
    from risk_management import PositionTracker

    tracker = PositionTracker(_NIVELES[side])
    salidas = []
    for vela, precio, high, low in mensajes:
        salidas.append(tracker.protective_exit(precio, spike=tracker.new_extremes(vela, high, low)))
    return salidas


@pytest.mark.parametrize(("side", "mensajes", "esperado"), [
    # el primer mensaje del proceso solo se recuerda: su rango puede ser anterior a la compra
    ("long", [(1, 100, 101, 90)], [None]),
    ("short", [(1, 100, 110, 99)], [None]),
    # misma vela: un pico nuevo que toca el stop sale al precio del stop
    ("long", [(1, 100, 101, 99), (1, 100, 101, 94)], [None, (95.0, "STOP")]),
    ("short", [(1, 100, 101, 99), (1, 100, 106, 99)], [None, (105.0, "STOP")]),
    # misma vela: un extremo que ya se había visto no cuenta
    ("long", [(1, 100, 101, 94), (1, 100, 101, 94)], [None, None]),
    ("short", [(1, 100, 106, 99), (1, 100, 106, 99)], [None, None]),
    # vela distinta: todo su rango es nuevo, aunque sea menor que el de la anterior
    ("long", [(1, 100, 101, 90), (2, 100, 101, 94)], [None, (95.0, "STOP")]),
    ("short", [(1, 100, 110, 99), (2, 100, 106, 99)], [None, (105.0, "STOP")]),
    # el precio actual más allá del stop manda sobre el pico
    ("long", [(1, 100, 101, 99), (1, 93, 101, 92)], [None, (93, "STOP")]),
    ("short", [(1, 100, 101, 99), (1, 107, 108, 99)], [None, (107, "STOP")]),
    # el pico del stop va antes que el objetivo del precio actual
    ("long", [(1, 100, 101, 99), (1, 111, 111, 94)], [None, (95.0, "STOP")]),
    ("short", [(1, 100, 101, 99), (1, 89, 106, 89)], [None, (105.0, "STOP")]),
    # un pico que solo toca el objetivo no cierra
    ("long", [(1, 100, 101, 99), (1, 100, 112, 99)], [None, None]),
    ("short", [(1, 100, 101, 99), (1, 100, 101, 88)], [None, None]),
])
def test_el_tracker_ve_los_picos_nuevos_que_tocan_el_stop(side, mensajes, esperado):
    assert _salidas(side, mensajes) == esperado


# ── Corregir con lo que dice Java (#187) ─────────────────────────────────────

def _bloquea(tracker, candle_ts):
    """True si en esa vela el tracker, sin posición, no deja comprar."""
    return tracker.actions(candle_ts, buy=True, sell=False) == []


def test_sync_con_posicion_la_deja_abierta_con_sus_niveles_y_su_lado():
    from risk_management import PositionTracker

    tracker = PositionTracker(_NIVELES["long"])
    tracker.sync(_NIVELES["short"], None)

    assert tracker.side == "short"
    assert tracker.protective_exit(106.0) == (106.0, "STOP")


def test_sync_sin_posicion_la_deja_cerrada():
    from risk_management import PositionTracker

    tracker = PositionTracker(_NIVELES["long"])
    tracker.sync(None, None)

    assert not tracker.is_open
    assert tracker.side is None
    assert not _bloquea(tracker, 1)


def test_sync_apunta_la_vela_del_stop_si_creia_estar_dentro():
    from risk_management import PositionTracker

    tracker = PositionTracker(_NIVELES["long"])
    tracker.close(stopped_at=1)
    tracker.open(95.0, 110.0)
    tracker.sync(None, 2)

    assert _bloquea(tracker, 2)


def test_sync_apunta_la_vela_del_stop_si_no_tenia_ninguna():
    from risk_management import PositionTracker

    tracker = PositionTracker()
    tracker.sync(None, 2)

    assert _bloquea(tracker, 2)


def test_sync_no_pisa_la_vela_del_stop_que_emitio_el_propio_motor():
    from risk_management import PositionTracker

    tracker = PositionTracker(_NIVELES["long"])
    tracker.close(stopped_at=1)
    tracker.sync(None, 2)  # la hora de Java cae ya en la vela siguiente

    assert _bloquea(tracker, 1)
    assert not _bloquea(tracker, 2)


def test_sync_sin_hora_de_stop_no_borra_la_apuntada():
    from risk_management import PositionTracker

    tracker = PositionTracker(_NIVELES["long"])
    tracker.close(stopped_at=1)
    tracker.sync(None, None)

    assert _bloquea(tracker, 1)


# ── Cartera: dinero libre y riesgo abierto ───────────────────────────────────

def test_el_nocional_no_supera_el_dinero_libre():
    # por riesgo serían 100 unidades y por el tope 25; solo quedan 500 libres
    assert position_size(10_000, 0.05, 100.0, 95.0, available=500.0) == pytest.approx(5.0)
    assert position_size(10_000, 0.05, 100.0, 95.0, available=0.0) == 0.0
    assert position_size(10_000, 0.05, 100.0, 95.0, available=-3.0) == 0.0


def test_tres_riesgos_del_2_por_ciento_caben_justo_en_el_6():
    tres = 0.0
    for _ in range(2):
        tres += 10_000 * 0.02

    assert not exceeds_open_risk(10_000, tres, 10_000 * 0.02)
    assert not exceeds_open_risk(10_000, 10_000 * 0.04, 10_000 * 0.02 + 1e-10)
    assert exceeds_open_risk(10_000, 10_000 * 0.06, 1.0)
