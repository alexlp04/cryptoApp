"""test_engine_backtest.py — Backtest con modelo IA: ventana de evaluación y un modelo por símbolo."""
from __future__ import annotations

import engine_backtest
import numpy as np
import pandas as pd
import pytest
from backtest_engine import run_backtest_with_predictions


class _Strategy:
    capital = 10_000.0
    risk_per_trade = 0.02
    timeframe = "1h"

    def get_name(self):
        return "StubStrategy"

    def get_warmup_period(self):
        return 2

    def populate_indicators(self, df):
        return df

    def get_feature_columns(self, df):
        return ["close"]

    def should_close(self, row, entry_price):
        return False


class _Model:
    def __init__(self, warmup=None, train_end_ts=None):
        self.warmup_candles = warmup
        self.train_end_ts = train_end_ts


def _df(n=10):
    return pd.DataFrame({"timestamp": np.arange(n) * 1000, "close": np.linspace(100, 110, n)})


def test_la_ventana_descarta_warmup_y_tramo_de_entrenamiento():
    df = engine_backtest._evaluation_window(_df(10), _Model(warmup=2, train_end_ts=5000), _Strategy(), False, "X")

    assert df["timestamp"].tolist() == [6000, 7000, 8000, 9000]


def test_include_train_conserva_el_tramo_de_entrenamiento_pero_no_el_warmup():
    df = engine_backtest._evaluation_window(_df(10), _Model(warmup=2, train_end_ts=5000), _Strategy(), True, "X")

    assert df["timestamp"].iloc[0] == 2000 and len(df) == 8


def test_modelo_sin_corte_evalua_todo_tras_el_warmup_de_la_estrategia():
    df = engine_backtest._evaluation_window(_df(10), _Model(), _Strategy(), False, "X")

    assert len(df) == 8  # warmup_period de la estrategia = 2


def test_cada_simbolo_carga_su_propio_modelo_y_el_que_falta_se_omite(monkeypatch, tmp_path):
    velas = {s: [{"timestamp": i * 1000, "open": 1, "high": 1, "low": 1, "close": 100 + i, "volume": 1}
                 for i in range(10)] for s in ("BTCUSDT", "ETHUSDT", "SOLUSDT")}
    payload = {"strategy_path": "x.py", "strategy_name": "S", "timeframe": "1h",
               "velas": velas, "model_name": "xgb"}
    loaded: list = []

    def fake_load_model(model_name, timeframe, symbol, strategy_name=None):
        loaded.append((symbol, strategy_name))
        if symbol == "SOLUSDT":
            raise FileNotFoundError("sin modelo")
        return _Model(warmup=1, train_end_ts=None), "ml_standard", None

    responses: list = []
    monkeypatch.setattr(engine_backtest, "read_request_payload", lambda: payload)
    monkeypatch.setattr(engine_backtest, "load_strategy_by_path", lambda *a, **k: _Strategy())
    monkeypatch.setattr(engine_backtest, "load_model", fake_load_model)
    monkeypatch.setattr(engine_backtest, "crear_carpeta_estrategia", lambda name: str(tmp_path))
    monkeypatch.setattr(engine_backtest, "_generar_predicciones",
                        lambda model, mtype, strat, df, lc: np.zeros(len(df), dtype=int))
    monkeypatch.setattr(engine_backtest, "write_response", lambda t, body: responses.append(body))

    engine_backtest.main()

    assert [s for s, _ in loaded] == ["BTCUSDT", "ETHUSDT", "SOLUSDT"]
    assert all(name == "StubStrategy" for _, name in loaded)
    assert responses[0]["skipped_symbols"] == ["SOLUSDT"]
    assert [s["symbol"] for s in responses[0]["stats"]] == ["BTCUSDT", "ETHUSDT"]


def test_main_reporta_error_si_falta_strategy_path(monkeypatch):
    errores: list = []
    monkeypatch.setattr(engine_backtest, "read_request_payload", lambda: {"timeframe": "1h"})
    monkeypatch.setattr(engine_backtest, "write_error", lambda t, msg: errores.append(msg))

    with pytest.raises(SystemExit):
        engine_backtest.main()

    assert "strategy_path" in errores[0]


# ── Decodificación binaria y datos corruptos (#101) ─────────────────────────

class _FakeNet:
    def __init__(self, raw):
        self._raw = np.asarray(raw)

    def predict(self, x, verbose=0):
        return self._raw


def test_softmax_binario_sin_label_classes_puede_predecir_compra():
    # antes: 2 columnas → índice - 1 → {-1, 0}: nunca había una compra (1)
    probs = [[0.2, 0.8], [0.9, 0.1]]

    preds = engine_backtest._generar_predicciones(_FakeNet(probs), "deep_learning", _Strategy(), _df(2), None)

    assert preds.tolist() == [1, -1]  # señales: la clase 0 de un modelo binario vende


def test_sigmoide_con_banda_neutra_no_genera_valores_basura():
    probs = [[0.9], [0.5], [0.1]]

    preds = engine_backtest._generar_predicciones(_FakeNet(probs), "deep_learning", _Strategy(), _df(3), None)

    assert preds.tolist() == [1, 0, -1]  # 0.5 cae en la banda neutra: ni entra ni cierra (antes -100)


def test_velas_con_close_cero_se_descartan_en_vez_de_dividir_por_cero(monkeypatch, tmp_path):
    class BuyAll(_Strategy):
        def should_buy(self, row):
            return True

        def should_sell(self, row):
            return False

    velas = {"BTCUSDT": [
        {"timestamp": i * 1000, "open": 1, "high": 1, "low": 1, "close": 0 if i == 2 else 100 + i, "volume": 1}
        for i in range(8)]}
    payload = {"strategy_path": "x.py", "strategy_name": "S", "timeframe": "1h", "velas": velas}
    responses: list = []
    monkeypatch.setattr(engine_backtest, "read_request_payload", lambda: payload)
    monkeypatch.setattr(engine_backtest, "load_strategy_by_path", lambda *a, **k: BuyAll())
    monkeypatch.setattr(engine_backtest, "crear_carpeta_estrategia", lambda name: str(tmp_path))
    monkeypatch.setattr(engine_backtest, "write_response", lambda t, body: responses.append(body))

    engine_backtest.main()  # antes: ZeroDivisionError y SystemExit(1)

    assert responses[0]["status"] == "success"


# ── Columnas guardadas con el modelo (#62) ──────────────────────────────────

def test_las_columnas_del_modelo_mandan_sobre_las_de_la_estrategia():
    visto = {}

    class _Net(_FakeNet):
        def predict(self, x, verbose=0):
            visto["forma"] = x.shape
            return self._raw

    net = _Net([[0.2, 0.8]])
    net.feature_cols = ["close"]  # la estrategia pide otras; el modelo se entrenó solo con esta

    engine_backtest._generar_predicciones(net, "deep_learning", _Strategy(), _df(1), None)

    assert visto["forma"] == (1, 1)


def test_si_falta_una_columna_del_modelo_el_backtest_falla_en_alto():
    net = _FakeNet([[0.2, 0.8]])
    net.feature_cols = ["no_existe"]

    with pytest.raises(ValueError, match="no_existe"):
        engine_backtest._generar_predicciones(net, "deep_learning", _Strategy(), _df(1), None)


# ── El backtest decide como el motor en vivo (#194) ──────────────────────────

class _Binario:
    """Modelo de subir/bajar: la clase y su seguridad salen de dos columnas de la vela."""
    classes_ = (0, 1)
    feature_cols = ("clase", "confianza")

    def predict(self, x):
        return x[:, 0].astype(int)

    def predict_proba(self, x):
        confianza = x[:, 1].astype(float).round(4)  # x llega en float32, que no guarda un 0.52 exacto
        sube = np.where(x[:, 0] == 1, confianza, 1 - confianza)
        return np.column_stack([1 - sube, sube])


class _Cortos(_Strategy):
    allow_short = True

    def get_stop_loss(self, entry_price, row):
        return entry_price * 0.5

    def get_take_profit(self, entry_price, row):
        return entry_price * 10

    def get_short_stop_loss(self, entry_price, row):
        return entry_price * 1.5

    def get_short_take_profit(self, entry_price, row):
        return entry_price * 0.1


class _Largos(_Cortos):
    allow_short = False


def _operaciones(strategy, clases, confianzas, minimos=None):
    """Lados de las operaciones del backtest con las señales de _Binario (precio plano a 100)."""
    n = len(clases)
    df = pd.DataFrame({"timestamp": np.arange(n) * 1000, "open": 100.0, "high": 100.0,
                       "low": minimos or [100.0] * n, "close": 100.0,
                       "clase": clases, "confianza": confianzas})
    senales = engine_backtest._generar_predicciones(_Binario(), "ml_standard", strategy, df, [0, 1])
    eventos: list[tuple] = []
    run_backtest_with_predictions(strategy, df, senales, "X", fee_rate=0, slippage=0,
                                  on_trade=lambda lado, _precio, marca, *_: eventos.append((lado, marca)))
    return eventos


@pytest.mark.parametrize(("confianza", "esperado"), [
    (0.51, []),
    (0.52, [("BUY", 0), ("SELL", 1000)]),
])
def test_un_modelo_binario_solo_opera_desde_el_umbral_del_motor_en_vivo(confianza, esperado):
    assert _operaciones(_Largos(), [1, 1], [confianza, confianza]) == esperado


def test_una_vela_con_un_indicador_vacio_no_llega_al_modelo():
    # rellenando con 0.0 la segunda vela sería "baja" y cerraría la posición
    eventos = _operaciones(_Largos(), [1, np.nan, 1, 1], [0.9, 0.0, 0.9, 0.9])

    assert eventos == [("BUY", 0), ("SELL", 3000)]  # solo el cierre forzado al final


def test_en_una_vela_con_un_indicador_vacio_el_stop_si_salta():
    eventos = _operaciones(_Largos(), [1, np.nan, 1], [0.9, np.nan, 0.0], minimos=[100.0, 40.0, 100.0])

    assert eventos == [("BUY", 0), ("SELL", 1000)]


def test_un_modelo_binario_abre_y_cubre_cortos_como_en_vivo():
    eventos = _operaciones(_Cortos(), [0, 1], [0.9, 0.9])

    assert eventos[:2] == [("SHORT", 0), ("COVER", 1000)]


# ── Toda moneda que no se prueba se dice (#185) ──────────────────────────────

class _NoTrades(_Strategy):
    def should_buy(self, row):
        return False

    def should_sell(self, row):
        return False


def _velas(n=10, close=100):
    return [{"timestamp": i * 1000, "open": 1, "high": 1, "low": 1, "close": close, "volume": 1} for i in range(n)]


def _ejecutar(monkeypatch, tmp_path, velas, **extra):
    """engine_backtest.main() con una petición en memoria; devuelve la respuesta."""
    payload = {"strategy_path": "x.py", "strategy_name": "S", "timeframe": "1h", "velas": velas, **extra}
    responses: list = []
    monkeypatch.setattr(engine_backtest, "read_request_payload", lambda: payload)
    monkeypatch.setattr(engine_backtest, "load_strategy_by_path", lambda *a, **k: extra.get("estrategia", _NoTrades()))
    monkeypatch.setattr(engine_backtest, "crear_carpeta_estrategia", lambda name: str(tmp_path))
    monkeypatch.setattr(engine_backtest, "write_response", lambda t, body: responses.append(body))
    engine_backtest.main()
    return responses[0]


def test_una_moneda_sin_velas_utiles_sale_en_skipped_symbols(monkeypatch, tmp_path):
    velas = {"BTCUSDT": _velas(), "ETHUSDT": [], "SOLUSDT": _velas(close=0)}

    respuesta = _ejecutar(monkeypatch, tmp_path, velas)

    assert respuesta["skipped_symbols"] == ["ETHUSDT", "SOLUSDT"]
    assert [s["symbol"] for s in respuesta["stats"]] == ["BTCUSDT"]


def test_una_moneda_sin_velas_que_evaluar_tras_el_entrenamiento_sale_en_skipped_symbols(monkeypatch, tmp_path):
    monkeypatch.setattr(engine_backtest, "load_model",
                        lambda *a, **k: (_Model(warmup=1, train_end_ts=10**9), "ml_standard", None))

    respuesta = _ejecutar(monkeypatch, tmp_path, {"BTCUSDT": _velas()}, model_name="xgb")

    assert respuesta["skipped_symbols"] == ["BTCUSDT"] and respuesta["stats"] == []


def test_el_csv_de_trades_solo_guarda_el_ultimo_backtest(monkeypatch, tmp_path):
    class BuyAll(_NoTrades):
        def should_buy(self, row):
            return True

        def get_stop_loss(self, entry_price, row):
            return entry_price * 0.9

        def get_take_profit(self, entry_price, row):
            return entry_price * 2

    csv = tmp_path / "BTCUSDT-1h-trades_backtest.csv"

    def backtest(estrategia):
        _ejecutar(monkeypatch, tmp_path, {"BTCUSDT": _velas()}, escribir_trades=True, estrategia=estrategia)

    backtest(BuyAll())
    primero = csv.read_text()
    backtest(BuyAll())
    assert csv.read_text() == primero  # antes: las operaciones salían dos veces

    backtest(_NoTrades())
    assert not csv.exists()  # antes: seguían las del backtest anterior


def test_el_error_que_recibe_java_no_lleva_la_traza(monkeypatch, caplog):
    errores: list = []
    monkeypatch.setattr(engine_backtest, "read_request_payload", lambda: {"timeframe": "1h"})
    monkeypatch.setattr(engine_backtest, "write_error", lambda t, msg: errores.append(msg))
    monkeypatch.setattr(engine_backtest.logger, "propagate", True)

    with pytest.raises(SystemExit) as salida:
        engine_backtest.main()

    assert salida.value.code == 1
    assert "Traceback" not in errores[0] and "\n" not in errores[0]
    assert "Traceback" in caplog.text  # la traza va al log


# ── La banda neutra de la sigmoide, como en vivo (#185) ──────────────────────

@pytest.mark.parametrize(("probabilidad", "mantiene"), [(0.50, True), (0.40, False)])
def test_con_sigmoide_la_banda_neutra_mantiene_la_posicion(monkeypatch, tmp_path, probabilidad, mantiene):
    class SoloModelo(_NoTrades):
        def get_stop_loss(self, entry_price, row):
            return entry_price * 0.9

        def get_take_profit(self, entry_price, row):
            return entry_price * 2

    modelo = _FakeNet([[0.9], [probabilidad], [probabilidad], [probabilidad]])
    modelo.warmup_candles, modelo.train_end_ts = 1, None
    monkeypatch.setattr(engine_backtest, "load_model", lambda *a, **k: (modelo, "deep_learning", None))
    velas = [{"timestamp": i * 1000, "open": 100 + i, "high": 100 + i, "low": 100 + i, "close": 100 + i,
              "volume": 1} for i in range(5)]

    stats = _ejecutar(monkeypatch, tmp_path, {"BTCUSDT": velas}, model_name="nn", estrategia=SoloModelo())["stats"][0]

    # Compra en 101. Si aguanta, se cierra al final en 104 (unos 50 de ganancia); si vende con la señal, en 102 (unos 15).
    assert stats["op_totales"] == 1
    assert (stats["retorno_total"] > 30) is mantiene


# ── Cartera y fechas (#189) ──────────────────────────────────────────────────

class _Media(_NoTrades):
    """Compra por encima de la media de 3 velas y vende por debajo."""

    def populate_indicators(self, df):
        df = df.copy()
        df["media"] = df["close"].rolling(3).mean()
        return df

    def should_buy(self, row):
        return bool(row["close"] > row["media"])

    def should_sell(self, row):
        return bool(row["close"] < row["media"])

    def get_stop_loss(self, entry_price, row):
        return row["media"] * 0.5

    def get_take_profit(self, entry_price, row):
        return entry_price * 10


_ENE = 1_704_067_200_000  # 2024-01-01 UTC


def _velas_diarias(closes):
    return [{"timestamp": _ENE + i * 86_400_000, "open": c, "high": c, "low": c, "close": c, "volume": 1}
            for i, c in enumerate(closes)]


def test_la_respuesta_lleva_la_cartera_con_todas_las_monedas(monkeypatch, tmp_path):
    velas = {s: _velas_diarias([100, 101, 102, 103, 90]) for s in ("BTCUSDT", "ETHUSDT")}

    respuesta = _ejecutar(monkeypatch, tmp_path, velas, estrategia=_Media())

    cartera = respuesta["cartera"]
    assert cartera["simbolos"] == ["BTCUSDT", "ETHUSDT"]
    assert cartera["comision"] == 0.006
    assert cartera["operaciones"] == 2
    assert respuesta["total_trades"] == 4
    assert cartera["capital_final"] == pytest.approx(10_000 + sum(s["retorno_total"] for s in respuesta["stats"]))


def test_desde_no_opera_antes_pero_los_indicadores_usan_las_velas_anteriores(monkeypatch, tmp_path):
    # la media de 3 ya vale el 2024-01-04: si se calculara solo desde esa fecha, la primera compra sería dos velas después
    velas = {"BTCUSDT": _velas_diarias([100, 101, 102, 103, 104, 105])}
    csv = tmp_path / "BTCUSDT-1h-trades_backtest.csv"

    respuesta = _ejecutar(monkeypatch, tmp_path, velas, estrategia=_Media(), desde="2024-01-04",
                          hasta="2024-01-05", escribir_trades=True)

    operaciones = pd.read_csv(csv)
    assert operaciones["timestamp"].tolist() == [_ENE + 3 * 86_400_000, _ENE + 4 * 86_400_000]
    assert respuesta["cartera"]["fecha_inicio"].startswith("2024-01-04")
    assert respuesta["cartera"]["fecha_fin"].startswith("2024-01-05")  # `hasta` incluida


def test_una_moneda_sin_velas_en_el_rango_sale_en_skipped_symbols(monkeypatch, tmp_path):
    velas = {"BTCUSDT": _velas_diarias([100, 101]), "ETHUSDT": _velas(5)}  # las de ETH son de 1970

    respuesta = _ejecutar(monkeypatch, tmp_path, velas, desde="2024-01-01")

    assert respuesta["skipped_symbols"] == ["ETHUSDT"]
    assert respuesta["cartera"]["simbolos"] == ["BTCUSDT"]


@pytest.mark.parametrize(("fechas", "mensaje"), [
    ({"desde": "01-01-2024"}, "desde"),
    ({"hasta": "2024-13-01"}, "hasta"),
    ({"desde": "2024-02-01", "hasta": "2024-01-01"}, "posterior"),
])
def test_las_fechas_mal_puestas_se_dicen(monkeypatch, tmp_path, fechas, mensaje):
    errores: list = []
    monkeypatch.setattr(engine_backtest, "write_error", lambda t, msg: errores.append(msg))

    velas = {"BTCUSDT": _velas()}

    with pytest.raises(SystemExit):
        _ejecutar(monkeypatch, tmp_path, velas, **fechas)

    assert mensaje in errores[0]


# ── Datos externos (#192) ────────────────────────────────────────────────────

class _ConDatos(_NoTrades):
    """Compra siempre que puede; los datos externos los pone el motor."""
    EXTERNAL_DATA = ("miedo_codicia",)

    def should_buy(self, row):
        return True

    def get_stop_loss(self, entry_price, row):
        return entry_price * 0.5

    def get_take_profit(self, entry_price, row):
        return entry_price * 10


def _externos(*filas) -> dict:
    """Filas (nombre, moneda, fecha) en el formato que manda Java."""
    return {"nombre": [f[0] for f in filas], "moneda": [f[1] for f in filas], "fecha": [f[2] for f in filas],
            "valor": [50.0] * len(filas), "visto_en": [0] * len(filas)}


def _miedo_del_2_de_enero() -> dict:
    return _externos(("miedo_codicia", "", "2024-01-02"))  # se ve desde el 4 a las 02:00


@pytest.mark.parametrize("modelo", [None, "nn"])
def test_solo_se_compra_en_las_velas_con_dato(monkeypatch, tmp_path, modelo):
    class _CompraSiempre:  # una predicción por fila recibida, también donde no hay dato si le llega
        def predict(self, x, verbose=0):
            return np.full((len(x), 1), 0.9)

    net = _CompraSiempre()
    net.warmup_candles, net.train_end_ts = 1, None
    monkeypatch.setattr(engine_backtest, "load_model", lambda *a, **k: (net, "deep_learning", None))
    if modelo:  # con la columna entre sus features: las filas con el hueco no llegan al modelo
        net.feature_cols = ["close", "ext_miedo_codicia"]
    velas = {"BTCUSDT": _velas_diarias([100, 101, 102, 103, 104, 105])}

    stats = _ejecutar(monkeypatch, tmp_path, velas, estrategia=_ConDatos(), timeframe="1d",
                      external_data=_miedo_del_2_de_enero(), model_name=modelo)["stats"][0]

    # La vela del día 4 cierra el 5 a las 00:00: es la primera con dato, y se compra a su cierre (103).
    sin_dato = 2 if modelo else 3  # el modo IA descarta antes la vela de calentamiento
    assert stats["velas_sin_externos"] == sin_dato
    assert stats["op_totales"] == 1
    assert stats["retorno_total"] == pytest.approx(_retorno_comprando_a(103, 105), abs=0.01)


def _retorno_comprando_a(entrada: float, salida: float) -> float:
    """PnL neto de un largo de 10 000 de capital, riesgo 2 % y stop a la mitad (costes por defecto)."""
    fill = entrada * 1.0005
    size = 10_000 * 0.02 / (fill - fill * 0.5)
    venta = salida * 0.9995
    return size * (venta - fill) - size * (fill + venta) * 0.006


@pytest.mark.parametrize(("serie", "externos", "mensaje"), [
    ("miedo_codicia", None, "miedo_codicia"),
    ("miedo_codicia", _externos(), "miedo_codicia"),
    ("funding", _externos(("funding", "BTC", "2024-01-02")), "funding de ETH"),
])
def test_una_serie_declarada_sin_ningun_dato_hace_fallar_el_backtest_entero(
        monkeypatch, tmp_path, serie, externos, mensaje):
    class Estrategia(_ConDatos):
        EXTERNAL_DATA = (serie,)

    errores: list = []
    monkeypatch.setattr(engine_backtest, "write_error", lambda t, msg: errores.append(msg))
    velas = {s: _velas_diarias([100, 101]) for s in ("BTCUSDT", "ETHUSDT")}
    estrategia = Estrategia()

    with pytest.raises(SystemExit):
        _ejecutar(monkeypatch, tmp_path, velas, estrategia=estrategia, timeframe="1d", external_data=externos)

    assert mensaje in errores[0]
    assert "haz fetch" in errores[0]


def test_sin_external_data_en_la_estrategia_lo_que_mande_java_no_cambia_nada(monkeypatch, tmp_path):
    velas = {"BTCUSDT": _velas_diarias([100, 101, 102, 103, 90])}

    sin = _ejecutar(monkeypatch, tmp_path, velas, estrategia=_Media(), timeframe="1d")
    con = _ejecutar(monkeypatch, tmp_path, velas, estrategia=_Media(), timeframe="1d",
                    external_data={"basura": 1})

    assert con == sin


def test_un_backtest_con_modelo_escribe_su_csv_si_se_pide(monkeypatch, tmp_path):
    class _CompraSiempre:
        warmup_candles, train_end_ts = 1, None

        def predict(self, x, verbose=0):
            return np.full((len(x), 1), 0.9)

    monkeypatch.setattr(engine_backtest, "load_model", lambda *a, **k: (_CompraSiempre(), "deep_learning", None))
    velas = {"BTCUSDT": _velas_diarias([100, 101, 102, 103])}

    _ejecutar(monkeypatch, tmp_path, velas, estrategia=_ConDatos(), timeframe="1d", model_name="nn",
              external_data=_miedo_del_2_de_enero(), escribir_trades=True)

    assert (tmp_path / "BTCUSDT-1d-trades_backtest.csv").exists()
