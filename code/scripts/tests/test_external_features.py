"""test_external_features.py — Qué valor de cada dato externo ve una estrategia en cada vela."""
from __future__ import annotations

from datetime import UTC, datetime

import numpy as np
import pandas as pd
import pytest
from backtest_engine import moneda_clasica, run_backtest, run_backtest_with_predictions
from external_features import DatosExternos, filas_sin_dato, moneda_de, series_de
from strategies.BaseStrategy import BaseStrategy


def ms(texto: str) -> int:
    return int(datetime.fromisoformat(texto).replace(tzinfo=UTC).timestamp() * 1000)


def tabla(*filas: tuple[str, str, str, float, int]) -> dict[str, list]:
    """Filas (nombre, moneda, fecha, valor, visto_en) en el formato que manda Java."""
    claves = ("nombre", "moneda", "fecha", "valor", "visto_en")
    return {clave: [fila[i] for fila in filas] for i, clave in enumerate(claves)}


def miedo(fecha: str, valor: float, visto_en: int = 0) -> tuple[str, str, str, float, int]:
    return ("miedo_codicia", "", fecha, valor, visto_en)


def ver(datos: DatosExternos, *momentos: int, nombre: str = "miedo_codicia", moneda: str = "") -> list[float]:
    return datos.valores(nombre, moneda, np.array(momentos)).tolist()


class _Estrategia(BaseStrategy):
    """Compra siempre (o se pone corta) y vende cuando el close vale 110."""
    EXTERNAL_DATA = ("miedo_codicia",)

    def __init__(self, corta: bool = False):
        super().__init__(10_000, 0.01)
        self.allow_short = corta
        self.recibido: pd.DataFrame | None = None

    def populate_indicators(self, df):
        self.recibido = df
        return df

    def should_buy(self, row):
        return not self.allow_short

    def should_sell(self, row):
        return row["close"] == 110

    def should_short(self, row):
        return True

    def should_cover(self, row):
        return row["close"] == 90

    def get_stop_loss(self, entry_price, row):
        return entry_price * 0.5

    def get_take_profit(self, entry_price, row):
        return entry_price * 3


def velas(*closes: float, inicio: str = "2024-01-11 12:00") -> pd.DataFrame:
    """Velas de 12h; `inicio` es la apertura de la primera."""
    marcas = [ms(inicio) + i * 43_200_000 for i in range(len(closes))]
    return pd.DataFrame({"timestamp": marcas, "open": closes, "high": closes, "low": closes,
                         "close": closes, "volume": 1.0})


# ── desde cuándo, qué versión y hasta cuándo ─────────────────────────────────

def test_el_dato_se_ve_desde_las_02_00():
    datos = DatosExternos(tabla(miedo("2024-01-10", 50)))  # retraso 1: desde el 12 a las 02:00

    antes, justo, mediodia = ver(datos, ms("2024-01-12 00:00"), ms("2024-01-12 02:00"), ms("2024-01-12 12:00"))

    assert np.isnan(antes)
    assert justo == mediodia == 50


def test_la_correccion_anterior_se_aplica_y_la_posterior_se_ignora():
    datos = DatosExternos(tabla(
        miedo("2024-01-10", 3, ms("2024-02-01 00:00")),
        miedo("2024-01-10", 2, ms("2024-01-12 02:00")),
        miedo("2024-01-10", 1, ms("2024-01-11 01:10")),
    ))

    assert ver(datos, ms("2024-01-12 12:00")) == [2]


def test_si_todas_las_versiones_son_tardias_vale_la_primera():
    datos = DatosExternos(tabla(miedo("2024-01-10", 9, ms("2024-03-01 00:00")),
                                miedo("2024-01-10", 8, ms("2024-02-01 00:00"))))

    assert ver(datos, ms("2024-01-12 12:00")) == [8]


def test_se_ve_la_fecha_mas_reciente_que_ya_vale():
    datos = DatosExternos(tabla(miedo("2024-01-11", 2), miedo("2024-01-10", 1)))

    assert ver(datos, ms("2024-01-12 12:00"), ms("2024-01-13 02:00")) == [1, 2]


def test_caduca_a_los_7_dias():
    datos = DatosExternos(tabla(miedo("2024-01-10", 50)))
    limite = ms("2024-01-19 02:00")

    justo, despues = ver(datos, limite, limite + 1)

    assert justo == 50
    assert np.isnan(despues)


def test_sin_datos_todo_es_nan():
    for datos in (DatosExternos(), DatosExternos({}), DatosExternos(tabla())):
        assert np.isnan(ver(datos, ms("2024-01-12 12:00"))).all()


def test_anadir_completa_y_no_duplica():
    datos = DatosExternos(tabla(miedo("2024-01-10", 1, 5)))

    datos.anadir(tabla(miedo("2024-01-10", 1, 5), miedo("2024-01-11", 2, 5)))
    datos.anadir(tabla(miedo("2024-01-10", 7, ms("2024-06-01 00:00"))))  # corrección tardía

    assert ver(datos, ms("2024-01-12 12:00"), ms("2024-01-13 12:00")) == [1, 2]


# ── nombres y monedas ────────────────────────────────────────────────────────

@pytest.mark.parametrize(("simbolo", "moneda"), [
    ("BTCEUR", "BTC"), ("BTCUSDT", "BTC"), ("ETHBTC", "ETH"), ("BNBFDUSD", "BNB"), ("DOTUSDC", "DOT"),
])
def test_moneda_de(simbolo, moneda):
    assert moneda_de(simbolo) == moneda


@pytest.mark.parametrize("simbolo", ["PEPEUSDT", "BTCXXX", "BTC"])
def test_moneda_sin_funding_es_un_error(simbolo):
    with pytest.raises(ValueError, match=simbolo):
        moneda_de(simbolo)


def test_el_funding_es_el_de_la_moneda_de_la_vela():
    estrategia = _Estrategia()
    estrategia.EXTERNAL_DATA = ("funding",)
    datos = DatosExternos(tabla(("funding", "BTC", "2024-01-10", 0.01, 0), ("funding", "ETH", "2024-01-10", 0.02, 0)))

    df = datos.enriquecer(estrategia, velas(100), "BTCEUR", "12h")

    assert df["ext_funding"].tolist() == [0.01]


def test_un_nombre_desconocido_o_un_texto_suelto_es_un_error():
    estrategia = _Estrategia()
    estrategia.EXTERNAL_DATA = ("miedo",)
    with pytest.raises(ValueError, match="miedo_codicia"):
        series_de(estrategia)
    estrategia.EXTERNAL_DATA = "funding"
    with pytest.raises(ValueError, match="tupla"):
        series_de(estrategia)


# ── enriquecer ───────────────────────────────────────────────────────────────

def test_enriquecer_mira_el_cierre_y_no_toca_el_df_recibido():
    datos = DatosExternos(tabla(miedo("2024-01-10", 50)))
    original = velas(100, 101, inicio="2024-01-11 12:00").set_index(pd.Index([7, 3]))
    original["timestamp"] = original["timestamp"].astype("float64")  # como en el motor en vivo
    copia = original.copy()

    df = datos.enriquecer(_Estrategia(), original, "BTCUSDT", "12h")

    assert np.isnan(df.loc[7, "ext_miedo_codicia"])  # cierra a las 00:00
    assert df.loc[3, "ext_miedo_codicia"] == 50  # cierra a las 12:00
    assert df.index.tolist() == [7, 3]
    pd.testing.assert_frame_equal(original, copia)


def test_sin_external_data_la_estrategia_recibe_el_mismo_df():
    estrategia = _Estrategia()
    estrategia.EXTERNAL_DATA = ()
    df = velas(100)

    DatosExternos().enriquecer(estrategia, df, "LOQUESEA", None)

    assert estrategia.recibido is df
    assert filas_sin_dato(estrategia, df) is None
    assert DatosExternos().sin_dato(estrategia, "LOQUESEA", 0) == []


def test_con_external_data_y_sin_timeframe_es_un_error():
    estrategia, df = _Estrategia(), velas(100)

    with pytest.raises(ValueError, match="timeframe"):
        run_backtest(estrategia, df, "BTCUSDT")


def test_sin_dato_dice_que_series_faltan():
    estrategia = _Estrategia()
    estrategia.EXTERNAL_DATA = ("miedo_codicia", "funding")
    datos = DatosExternos(tabla(miedo("2024-01-10", 50)))

    assert datos.sin_dato(estrategia, "BTCEUR", ms("2024-01-12 12:00")) == ["funding"]
    assert datos.sin_dato(estrategia, "BTCEUR", ms("2024-01-12 00:00")) == ["miedo_codicia", "funding"]


# ── backtest ─────────────────────────────────────────────────────────────────

def _datos_hasta_el_19() -> DatosExternos:
    return DatosExternos(tabla(miedo("2024-01-10", 50)))  # caduca el 19 a las 02:00


@pytest.mark.parametrize("corta", [False, True])
def test_clasica_sin_dato_no_entra(corta):
    # las velas cierran el 20 y el 21: el dato ya ha caducado
    operaciones, stats = run_backtest(_Estrategia(corta), velas(100, 100, 100, inicio="2024-01-20 00:00"), "BTCUSDT",
                                      timeframe="12h", datos=_datos_hasta_el_19())

    assert operaciones == 0
    assert stats["velas_sin_externos"] == 3


def test_clasica_sin_dato_si_sale_por_senal():
    # cierra el 18 12:00 (con dato, compra) y el 19 00:00; a las 12:00 ya no hay dato y vende en 110.
    # La última vela a otro precio: así el cierre forzado no se confunde con la venta por señal.
    df = velas(100, 100, 110, 120, inicio="2024-01-18 00:00")
    eventos: list[tuple] = []
    estrategia = _Estrategia()
    enriquecido = _datos_hasta_el_19().enriquecer(estrategia, df, "BTCUSDT", "12h")

    _simular(estrategia, enriquecido, eventos)

    assert eventos == [("BUY", 100.0), ("SELL", 110.0)]


def _simular(estrategia, df, eventos):
    from backtest_engine import run_portfolio

    run_portfolio(estrategia, [moneda_clasica(estrategia, "BTCUSDT", df)], 0.0, 0.0,
                  on_trade=lambda _s, lado, precio, *_: eventos.append((lado, precio)))


@pytest.mark.parametrize("neutral_mantiene", [False, True])
def test_la_ia_sin_dato_no_entra_ni_sale(neutral_mantiene):
    estrategia = _Estrategia()
    # con dato compra; sin dato la predicción pide vender (y en 2 clases el 0 también cerraría)
    df = _datos_hasta_el_19().enriquecer(
        estrategia, velas(100, 100, 100, 100, inicio="2024-01-18 00:00"), "BTCUSDT", "12h")
    predicciones = np.array([1, 1, -1, 0])
    eventos: list[tuple] = []

    stats = run_backtest_with_predictions(
        estrategia, df, predicciones, "BTCUSDT", fee_rate=0, slippage=0, hold_on_neutral=neutral_mantiene,
        on_trade=lambda lado, precio, marca, *_: eventos.append((lado, marca)))

    # solo el cierre forzado al acabar las velas
    assert eventos == [("BUY", df["timestamp"].iloc[0]), ("SELL", df["timestamp"].iloc[3])]
    assert stats["velas_sin_externos"] == 2


def test_la_ia_sin_dato_no_se_pone_corta():
    estrategia = _Estrategia(corta=True)
    df = _datos_hasta_el_19().enriquecer(estrategia, velas(100, 100, inicio="2024-01-20 00:00"), "BTCUSDT", "12h")
    eventos: list[str] = []

    run_backtest_with_predictions(estrategia, df, np.array([-1, -1]), "BTCUSDT",
                                  on_trade=lambda lado, *_: eventos.append(lado))

    assert eventos == []


@pytest.mark.parametrize("neutral_mantiene", [False, True])
def test_la_ia_sin_dato_no_cubre_el_corto_abierto(neutral_mantiene):
    estrategia = _Estrategia(corta=True)
    df = _datos_hasta_el_19().enriquecer(
        estrategia, velas(100, 100, 100, 100, 100, inicio="2024-01-18 00:00"), "BTCUSDT", "12h")
    predicciones = np.array([-1, -1, 1, 0, -1])  # las tres últimas velas ya no tienen dato
    eventos: list[tuple] = []

    run_backtest_with_predictions(
        estrategia, df, predicciones, "BTCUSDT", fee_rate=0, slippage=0, hold_on_neutral=neutral_mantiene,
        on_trade=lambda lado, precio, marca, *_: eventos.append((lado, marca)))

    # solo el cierre forzado al acabar las velas
    assert eventos == [("SHORT", df["timestamp"].iloc[0]), ("COVER", df["timestamp"].iloc[4])]


def test_un_dato_que_vale_deja_comprar():
    _, stats = run_backtest(_Estrategia(), velas(100, 100, inicio="2024-01-12 00:00"), "BTCUSDT",
                            timeframe="12h", datos=_datos_hasta_el_19())

    assert stats["velas_sin_externos"] == 0
    assert stats["op_totales"] == 1
