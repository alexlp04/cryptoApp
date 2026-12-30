"""test_backtest_cartera.py — Varias monedas con un solo capital, como en vivo, y su informe."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest
from backtest_engine import DEFAULT_FEE_RATE, moneda_clasica, run_backtest, run_portfolio
from strategies.BreakoutStrategy import BreakoutStrategy

_DIA = 86_400_000
_2021 = 1_609_459_200_000  # 2021-01-01 UTC


class _Guion:
    """Compra y vende donde lo diga la vela (columnas `compra` y `vende`); stop y objetivo proporcionales."""
    capital = 10_000.0
    risk_per_trade = 0.02
    timeframe = "1d"

    def __init__(self, stop=0.10, objetivo=10.0):
        self._stop, self._objetivo = stop, objetivo

    def should_buy(self, row):
        return bool(row["compra"])

    def should_sell(self, row):
        return bool(row["vende"])

    def should_close(self, row, entry_price):
        return False

    def get_stop_loss(self, entry_price, row):
        return entry_price * (1 - self._stop)

    def get_take_profit(self, entry_price, row):
        return entry_price * (1 + self._objetivo)


def _df(closes, compra=(), vende=(), inicio=0, paso=_DIA, lows=None):
    n = len(closes)
    return pd.DataFrame({
        "timestamp": _2021 + (inicio + np.arange(n)) * paso,
        "open": closes, "high": closes, "low": lows or closes, "close": [float(c) for c in closes], "volume": 1.0,
        "compra": [i in compra for i in range(n)], "vende": [i in vende for i in range(n)],
    })


def _cartera(frames, estrategia=None, fee_rate=0.0, slippage=0.0):
    estrategia = estrategia or _Guion()
    operaciones: list = []
    res = run_portfolio(estrategia, [moneda_clasica(estrategia, s, df) for s, df in frames.items()],
                        fee_rate, slippage, on_trade=lambda *a: operaciones.append(a))
    return res, operaciones


def test_la_comision_por_defecto_es_la_de_bit2me():
    assert DEFAULT_FEE_RATE == 0.006


def test_de_cinco_compras_a_la_vez_caben_tres_en_el_riesgo_abierto():
    df = _df([100, 100, 100], compra=(0,))

    res, _ = _cartera({s: df for s in "ABCDE"}, slippage=0.0005)

    assert res["cartera"]["operaciones"] == 3
    assert res["cartera"]["rechazadas_riesgo"] == 2
    assert res["cartera"]["rechazadas_capital"] == 0
    assert [s["op_totales"] for s in res["stats"]] == [1, 1, 1, 0, 0]


def test_sin_capital_libre_la_compra_se_rechaza():
    # stop al 1 %: cada posición llena su tope del 25 %, y la quinta ya no tiene dinero
    df = _df([100, 100], compra=(0,))

    res, _ = _cartera({s: df for s in "ABCDE"}, estrategia=_Guion(stop=0.01))

    assert res["cartera"]["rechazadas_capital"] == 1
    assert res["cartera"]["operaciones"] == 4


def test_lo_que_gana_una_moneda_cambia_el_tamano_de_la_siguiente_compra_de_otra():
    a = _df([100, 200, 200, 200], compra=(0,), vende=(1,))
    b = _df([100, 100, 100, 110], compra=(2,))

    solo, _ = _cartera({"B": b})
    juntas, _ = _cartera({"A": a, "B": b})

    # A gana 2 000 (20 unidades): el equity pasa de 10 000 a 12 000 y B compra un 20 % más
    assert juntas["stats"][1]["retorno_total"] == pytest.approx(1.2 * solo["stats"][0]["retorno_total"])


def test_el_stop_de_la_segunda_moneda_libera_el_hueco_para_la_primera_en_el_mismo_instante():
    # B, C y D ocupan el 5,7 % y no cabe otra; en la vela 1 salta el stop de B y A compra a ese cierre
    estrategia = _Guion()
    estrategia.risk_per_trade = 0.019
    a = _df([100, 100, 100], compra=(1,))
    b = _df([100, 100, 100], compra=(0,), lows=[100, 80, 100])
    otra = _df([100, 100, 100], compra=(0,))

    res, _ = _cartera({"A": a, "B": b, "C": otra, "D": otra}, estrategia=estrategia)

    assert res["cartera"]["rechazadas_riesgo"] == 0
    assert res["stats"][0]["op_totales"] == 1


def test_la_moneda_que_acaba_antes_cierra_a_su_ultimo_precio_y_las_demas_siguen():
    corta = _df([100, 120], compra=(0,))
    larga = _df([100, 100, 100, 130], compra=(2,))

    res, ops = _cartera({"A": corta, "B": larga})

    venta_a = next(o for o in ops if o[0] == "A" and o[1] == "SELL")
    assert venta_a[2] == 120
    assert venta_a[3] == corta["timestamp"].iloc[-1]
    # B compra con el equity ya con la ganancia de A: 20 % de 10 400 en 100 y sube un 30 %
    assert res["cartera"]["capital_final"] == pytest.approx(10_400 + 0.2 * 10_400 * 0.3)


def test_una_moneda_que_empieza_mas_tarde_no_rompe_la_curva_ni_comprar_y_mantener():
    a = _df([100, 100, 100, 100])
    b = _df([50, 100], inicio=2)

    res, _ = _cartera({"A": a, "B": b})

    cartera = res["cartera"]
    assert cartera["simbolos"] == ["A", "B"]
    assert cartera["capital_final"] == 10_000
    assert cartera["peor_caida_pct"] == 0
    # la mitad de B espera quieta y luego dobla; la de A no se mueve
    assert cartera["mantener"]["ganancia_pct"] == pytest.approx(50.0)
    assert cartera["mantener"]["peor_caida_pct"] == 0
    assert cartera["anual_pct"] is None
    assert cartera["mantener"]["anual_pct"] is None


def test_comprar_y_mantener_paga_slippage_y_comision_a_la_entrada_y_a_la_salida():
    res, _ = _cartera({"A": _df([100, 200])}, fee_rate=0.01, slippage=0.001)

    unidades = 10_000 / (100 * 1.001 * 1.01)
    assert res["cartera"]["mantener"]["ganancia_pct"] == pytest.approx((unidades * 200 * 0.999 * 0.99 / 10_000 - 1) * 100)


def test_el_producto_de_los_anios_es_la_ganancia_total():
    rng = np.random.default_rng(3)
    frames = {}
    for s in ("A", "B"):
        closes = list(100 * np.exp(np.cumsum(rng.normal(0.001, 0.03, 1100))))
        frames[s] = _df(closes, compra=set(range(5, 1100, 40)), vende=set(range(30, 1100, 40)))

    res, _ = _cartera(frames, fee_rate=0.006, slippage=0.0005)

    cartera = res["cartera"]
    anios = cartera["anios"]
    assert [a["anio"] for a in anios] == [2021, 2022, 2023, 2024]
    for clave, total in (("ganancia_pct", cartera["ganancia_pct"]),
                         ("mantener_pct", cartera["mantener"]["ganancia_pct"])):
        assert np.prod([1 + a[clave] / 100 for a in anios]) == pytest.approx(1 + total / 100)
    assert sum(a["operaciones"] for a in anios) == cartera["operaciones"]
    assert all(a["peor_caida_pct"] >= 0 and a["mantener_caida_pct"] >= 0 for a in anios)
    assert cartera["anual_pct"] == pytest.approx(((cartera["capital_final"] / 10_000) ** (365 / 1100) - 1) * 100)


def test_las_comisiones_son_la_suma_de_las_de_cada_operacion():
    frames = {"A": _df([100, 200], compra=(0,)), "B": _df([100, 50], compra=(0,))}

    res, _ = _cartera(frames, fee_rate=0.01)
    gratis, _ = _cartera(frames)

    # las dos compran 20 unidades a 100 antes de cerrar nada; A sale a 200 y B, con un hueco bajo su stop, a 50
    assert res["cartera"]["comisiones"] == pytest.approx(0.01 * 20 * (100 + 200) + 0.01 * 20 * (100 + 50))
    assert gratis["cartera"]["comisiones"] == 0


def _paseo(n=2000):
    rng = np.random.default_rng(189)
    close = 100 * np.exp(np.cumsum(rng.normal(0.001, 0.02, n)))
    return pd.DataFrame({"timestamp": 1_600_000_000_000 + np.arange(n) * 43_200_000, "open": close,
                         "high": close * 1.01, "low": close * 0.99, "close": close, "volume": 1.0})


def test_con_una_moneda_da_lo_mismo_que_el_simulador_de_una_moneda_de_prod():
    """Valores sacados del backtest_engine.py de origin/prod (antes de la cartera) con las mismas velas."""
    operaciones, stats = run_backtest(BreakoutStrategy(10_000, 0.02), _paseo(), "X", fee_rate=0.001)

    esperado = {
        "symbol": "X", "op_ganadas": 12, "op_perdidas": 5, "op_totales": 17, "max_drawdown": 949.5338855006466,
        "max_drawdown_pct": 7.264279547650218, "abs_drawdown": 106.20914064318276,
        "retorno_acumulado": 36.93784881449621, "retorno_total": 3693.784881449621, "win_rate": 70.58823529411765,
        "profit_factor": 4.799099728086092, "sharpe": 1.404957, "fecha_inicio": "2020-09-13T12:26:40+00:00",
        "fecha_fin": "2023-06-10T00:26:40+00:00", "resultado": "GANANCIA",
    }
    assert operaciones == 2 * esperado["op_totales"]
    # aproximado: el último decimal cambia de un procesador a otro
    assert {k: stats[k] for k in esperado} == pytest.approx(esperado, rel=1e-12)


@pytest.mark.parametrize(("velas", "entero"), [(730, True), (400, False)])
def test_un_anio_entero_en_velas_de_12h_tiene_ganancia_anual(velas, entero):
    # la última vela empieza 12 horas antes de acabar el año: su duración también cuenta
    df = _df([100] * (velas - 1) + [110], paso=_DIA // 2)

    cartera = _cartera({"A": df})[0]["cartera"]

    if entero:
        assert cartera["mantener"]["anual_pct"] == pytest.approx(cartera["mantener"]["ganancia_pct"])
        assert cartera["anual_pct"] == pytest.approx(cartera["ganancia_pct"])
    else:
        assert cartera["anual_pct"] is None
        assert cartera["mantener"]["anual_pct"] is None
