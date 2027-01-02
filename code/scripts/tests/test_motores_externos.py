"""test_motores_externos.py — Los motores en vivo y sus comprobadores ven los mismos datos externos que el backtest."""
from __future__ import annotations

import asyncio
import gzip
import json
import logging
from datetime import UTC, datetime

import engine_ai_rt
import engine_rt
import numpy as np
import pandas as pd
import pytest
import rt_stream
import shared_utils
from consistency_check import check_consistency
from external_features import DatosExternos
from replay_check import leer_externos, replay_vs_backtest

HOUR = 3_600_000
VELA = 12 * HOUR
INICIO = int(datetime(2024, 1, 1, tzinfo=UTC).timestamp() * 1000)


def _ms(dia: int, hora: int = 0) -> int:
    return int(datetime(2024, 1, dia, hora, tzinfo=UTC).timestamp() * 1000)


def _tabla(*filas) -> dict:
    """filas: (nombre, moneda, día de enero de 2024, valor, visto_en)."""
    nombres, monedas, dias, valores, vistos = zip(*filas, strict=True)
    return {"nombre": list(nombres), "moneda": list(monedas), "fecha": [f"2024-01-{d:02d}" for d in dias],
            "valor": list(valores), "visto_en": list(vistos)}


def _miedo() -> dict:
    """Llega a partir del día 8, se corrige y deja de llegar el 20 (caduca); vuelve el 40."""
    filas = [("miedo_codicia", "", dia, 30.0, 0) for dia in range(8, 13)]
    # El 13 se vio a tiempo primero 30 y luego 80: vale 80. La corrección tardía a 30 no cambia el pasado.
    filas += [("miedo_codicia", "", 13, 30.0, 0), ("miedo_codicia", "", 13, 80.0, 1),
              ("miedo_codicia", "", 13, 30.0, _ms(30))]
    filas += [("miedo_codicia", "", dia, 80.0 if dia < 17 else 30.0, 0) for dia in range(14, 21)]
    tabla = _tabla(*filas)
    for nombre, valores in (("nombre", "miedo_codicia"), ("moneda", ""), ("valor", 30.0), ("visto_en", 0)):
        tabla[nombre].append(valores)
    tabla["fecha"].append("2024-02-09")
    return tabla


class _ConMiedo:
    """Compra cada 10 velas salvo con codicia y vende 5 después. Sin dato diría que compra: lo impide el motor."""
    EXTERNAL_DATA = ("miedo_codicia",)
    WARMUP_PERIOD = 20
    capital = 10_000.0
    risk_per_trade = 0.01

    def get_warmup_period(self) -> int:
        return 20

    def get_name(self) -> str:
        return "ConMiedo"

    def populate_indicators(self, df: pd.DataFrame) -> pd.DataFrame:
        df["mom"] = df["close"].pct_change(5)
        return df

    def get_feature_columns(self, df: pd.DataFrame) -> list[str]:
        return ["mom", "ext_miedo_codicia"]

    def should_buy(self, row: dict) -> bool:
        return int(row["timestamp"]) // VELA % 10 == 0 and not row["ext_miedo_codicia"] >= 50

    def should_sell(self, row: dict) -> bool:
        return int(row["timestamp"]) // VELA % 10 == 5

    def should_close(self, row: dict, entry_price: float) -> bool:
        return False

    def get_stop_loss(self, entry_price: float, row: dict) -> float:
        return entry_price * 0.5

    def get_take_profit(self, entry_price: float, row: dict) -> float:
        return entry_price * 10


class _Modelo:
    """Sube si hay momento y no hay codicia; baja si el momento cae."""
    classes_ = (-1, 0, 1)
    feature_cols = ("mom", "ext_miedo_codicia")

    def predict(self, x):
        mom = np.nan_to_num(x[:, 0])
        return np.where((mom > 0.001) & ~(x[:, 1] >= 50), 1, np.where(mom < -0.001, -1, 0))

    def predict_proba(self, x):
        return np.eye(3)[self.predict(x) + 1]


def _velas(n: int = 130, inicio: int = INICIO) -> pd.DataFrame:
    close = 100 * np.exp(np.cumsum(np.random.default_rng(5).normal(0, 0.004, n)))
    return pd.DataFrame({"timestamp": inicio + np.arange(n, dtype=np.int64) * VELA, "open": close,
                         "high": close * 1.001, "low": close * 0.999, "close": close, "volume": 1.0})


# ── Replay: el motor en vivo hace lo mismo que el backtest ───────────────────

@pytest.mark.parametrize("modelo", [None, (_Modelo(), None)], ids=["clasico", "ia"])
def test_el_replay_coincide_con_datos_que_llegan_se_corrigen_y_caducan(modelo):
    datos = DatosExternos(_miedo())

    df = _velas(200, inicio=INICIO - 60 * VELA)  # 60 sembradas (la IA exige 50) y el replay desde el 1 de enero

    r = replay_vs_backtest(_ConMiedo, df, window=60, candles=140, ai_model=modelo, datos=datos)

    assert not r["only_backtest"]
    assert not r["only_rt"]
    compras = [t for a, t in r["matched_keys"] if a == "BUY"]
    assert compras, "el escenario debe comprar para que la comparación valga"
    sin_dato = datos.valores("miedo_codicia", "", np.array(compras) + VELA)
    assert not np.isnan(sin_dato).any(), "ninguna compra en una vela sin dato"


def test_el_funding_del_replay_es_el_de_la_moneda_del_symbol():
    class ConFunding(_ConMiedo):
        EXTERNAL_DATA = ("funding",)

        def should_buy(self, row):
            return int(row["timestamp"]) // VELA % 10 == 0

    datos = DatosExternos(_tabla(*[("funding", "BTC", dia, 0.0001, 0) for dia in range(1, 32)]))
    df = _velas(80)

    con = replay_vs_backtest(ConFunding, df, window=20, candles=60, datos=datos, symbol="BTCEUR")
    sin = replay_vs_backtest(ConFunding, df, window=20, candles=60, datos=datos, symbol="ETHEUR")

    assert con["backtest"] > 0
    assert con["matched"] == con["backtest"] == con["rt"]
    assert sin["backtest"] == sin["rt"] == 0


def test_los_externos_se_leen_de_un_csv_comprimido_sin_visto_en(tmp_path):
    fichero = tmp_path / "externos.csv.gz"
    with gzip.open(fichero, "wt", encoding="utf-8") as fh:
        fh.write("nombre,moneda,fecha,valor\nmiedo_codicia,,2024-01-08,30\nfunding,BTC,2024-01-08,0.5\n")

    datos = leer_externos(str(fichero))

    momento = np.array([_ms(12)])
    assert datos.valores("miedo_codicia", "", momento)[0] == 30
    assert datos.valores("funding", "BTC", momento)[0] == 0.5


def test_consistency_check_anade_los_externos_en_las_tres_llamadas():
    vistas: list[bool] = []

    class Mira(_ConMiedo):
        def populate_indicators(self, df):
            vistas.append("ext_miedo_codicia" in df.columns)
            return super().populate_indicators(df)

    r = check_consistency(Mira(), _velas(), window=20, samples=10, datos=DatosExternos(_miedo()))

    assert vistas == [True] * 21
    assert not r["lookahead"]["columns"]
    assert not r["buffer"]["columns"]


# ── Motores en marcha ────────────────────────────────────────────────────────

class _Stop(Exception):
    pass


class _FakeWS:
    def __init__(self, mensajes):
        self._mensajes = mensajes

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc):
        return False

    def __aiter__(self):
        async def gen():
            for m in self._mensajes():
                yield m
        return gen()


def _cierre(i: int) -> str:
    return json.dumps({"k": {"t": INICIO + i * VELA, "o": "100", "h": "100", "l": "100", "c": "100", "v": "1",
                             "x": True}})


def _senales(monkeypatch, capsys, strategy, mensajes, datos, open_position=None):
    async def fake_sleep(delay):
        raise _Stop

    monkeypatch.setattr(engine_rt, "load_strategy_by_path", lambda *a, **k: strategy)
    monkeypatch.setattr(engine_rt, "fetch_recent_klines", lambda *a, **k: [])
    monkeypatch.setattr(shared_utils, "fetch_klines_since", lambda *a, **k: [])
    monkeypatch.setattr(rt_stream.websockets, "connect", lambda url: _FakeWS(mensajes))
    monkeypatch.setattr(asyncio, "sleep", fake_sleep)
    with pytest.raises(_Stop):
        asyncio.run(engine_rt.run_symbol("BTCUSDT", "12h", "x.py", 1000.0, 0.02, False,
                                         open_position=open_position, datos=datos))
    return [json.loads(ln.split("\t", 1)[1])["action"] for ln in capsys.readouterr().out.splitlines()
            if ln.startswith("SIGNAL")]


class _Siempre(_ConMiedo):
    WARMUP_PERIOD = 1

    def get_warmup_period(self):
        return 1

    def should_buy(self, row):
        return True

    def should_sell(self, row):
        return False


def test_un_aviso_a_mitad_de_sesion_cambia_la_decision_siguiente(monkeypatch, capsys):
    datos = DatosExternos()

    def mensajes():
        yield _cierre(20)  # 11 de enero: sin dato todavía
        datos.anadir(_tabla(("miedo_codicia", "", 9, 30.0, 0)))
        yield _cierre(21)

    assert _senales(monkeypatch, capsys, _Siempre(), mensajes, datos) == ["BUY"]


@pytest.mark.parametrize(("externos", "esperado"), [
    ([("miedo_codicia", "", 9, 30.0, 0)], ["SELL", "SHORT"]),
    ([], ["SELL"]),
], ids=["con dato", "sin dato"])
def test_sin_dato_se_vende_pero_no_se_gira_a_corto(monkeypatch, capsys, externos, esperado):
    class Giro(_Siempre):
        allow_short = True

        def should_sell(self, row):
            return True

        def should_short(self, row):
            return True

        def should_cover(self, row):
            return False

        def get_short_stop_loss(self, entry_price, row):
            return entry_price * 1.5

        def get_short_take_profit(self, entry_price, row):
            return entry_price * 0.5

    datos = DatosExternos(_tabla(*externos) if externos else None)
    posicion = {"stop": 50.0, "take_profit": 200.0, "side": "LONG"}

    assert _senales(monkeypatch, capsys, Giro(), lambda: [_cierre(20)], datos, posicion) == esperado


@pytest.mark.parametrize("features", [("mom", "ext_miedo_codicia"), ("mom",)],
                         ids=["la serie es feature", "la serie no es feature"])
def test_la_ia_no_predice_sin_dato(features):
    # Sin la serie entre las features no hay NaN que lo delate: calla por EXTERNAL_DATA, como el backtest.
    modelo = _Modelo()
    modelo.feature_cols = features
    buffer = _velas(30).to_dict("records")

    sin = engine_ai_rt._prepare_feature_row(buffer, _ConMiedo(), "BTCUSDT", "m", modelo, DatosExternos(), "12h")
    con = engine_ai_rt._prepare_feature_row(
        buffer, _ConMiedo(), "BTCUSDT", "m", modelo,
        DatosExternos(_tabla(("miedo_codicia", "", 13, 30.0, 0))), "12h")

    assert sin is None
    assert con.shape == (1, len(features))


# ── Latido y arranque ────────────────────────────────────────────────────────

def test_el_latido_lleva_las_series_que_faltan_y_se_avisa_una_vez(monkeypatch, caplog):
    datos = DatosExternos()
    reloj = [_ms(12) / 1000]
    monkeypatch.setattr(shared_utils.time, "time", lambda: reloj[0])
    sin_externos = shared_utils.vigilar_externos(datos, _ConMiedo(), ["BTCUSDT", "ETHUSDT"], logging.getLogger("x"))

    with caplog.at_level(logging.INFO):
        assert sin_externos() == ["miedo_codicia"]
        assert sin_externos() == ["miedo_codicia"]
        datos.anadir(_tabla(("miedo_codicia", "", 9, 30.0, 0)))
        assert sin_externos() == []
        assert sin_externos() == []
        assert [r.levelname for r in caplog.records] == ["WARNING", "WARNING", "INFO", "INFO"]
        reloj[0] = _ms(25) / 1000  # caduca sin que llegue nada
        assert sin_externos() == ["miedo_codicia"]

    linea = shared_utils.build_heartbeat_line({}, ["miedo_codicia"])
    assert json.loads(linea.split("\t", 1)[1])["sin_externos"] == ["miedo_codicia"]


@pytest.mark.parametrize(("motor", "extra"), [(engine_rt, ()), (engine_ai_rt, ("xgb",))], ids=["clasico", "ia"])
@pytest.mark.parametrize(("series", "symbol"), [(("no_existe",), "BTCUSDT"), (("funding",), "PEPEUSDT")])
def test_una_serie_desconocida_o_sin_funding_para_el_motor_antes_de_conectar(
        monkeypatch, motor, extra, series, symbol):
    class Mala(_ConMiedo):
        EXTERNAL_DATA = series

    async def no_debe_arrancar(*a, **k):
        raise AssertionError("abrió el stream")

    monkeypatch.setattr(motor, "load_strategy_by_path", lambda *a, **k: Mala())
    monkeypatch.setattr(motor, "run_symbol", no_debe_arrancar)

    arranque = motor.run_all([symbol], "12h", "x.py", *extra, 1000.0, 0.02, False)
    with pytest.raises(ValueError):
        asyncio.run(arranque)


@pytest.mark.parametrize("motor", [engine_rt, engine_ai_rt], ids=["clasico", "ia"])
def test_main_lee_los_externos_del_payload_y_escucha_los_siguientes(monkeypatch, motor):
    payload = {"symbols": ["BTCUSDT"], "timeframe": "12h", "strategy_path": "x.py", "model_name": "xgb",
               "external_data": _tabla(("miedo_codicia", "", 9, 30.0, 0))}
    escucha: list = []
    recibido: dict = {}

    async def fake_run_all(**kwargs):
        recibido.update(kwargs)

    monkeypatch.setattr(motor, "open_raw_stdin", lambda: None)
    monkeypatch.setattr(motor, "read_request_payload", lambda stream: payload)
    monkeypatch.setattr(motor, "listen_java_messages", lambda s, u, anadir: escucha.append(anadir))
    monkeypatch.setattr(motor, "run_all", fake_run_all)
    motor.main()

    datos = recibido["datos"]
    assert datos.valores("miedo_codicia", "", np.array([_ms(12)]))[0] == 30
    assert escucha == [datos.anadir]
