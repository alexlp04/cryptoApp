"""test_engine_rt.py — Buffer de velas y deduplicación de señales del motor RT."""
from __future__ import annotations

from collections import deque

from engine_rt import _buffer_size
from shared_utils import upsert_candle as _upsert_candle


def _candle(ts: int, close: float) -> dict:
    return {"timestamp": ts, "open": close, "high": close, "low": close, "close": close, "volume": 1.0}


def test_upsert_replaces_in_progress_candle():
    # Cada tick de la vela abierta llega con el mismo open_time: debe sustituir, no añadir (#58).
    buf: deque = deque(maxlen=10)
    for tick in range(30):
        _upsert_candle(buf, _candle(1000, 100.0 + tick))

    assert len(buf) == 1
    assert buf[-1]["close"] == 129.0


def test_upsert_appends_new_candle():
    buf: deque = deque(maxlen=10)
    _upsert_candle(buf, _candle(1000, 1.0))
    _upsert_candle(buf, _candle(2000, 2.0))

    assert [c["timestamp"] for c in buf] == [1000, 2000]


def test_buffer_holds_at_least_the_strategy_warmup():
    # Con WARMUP_PERIOD=300 y max_candles=100 el buffer nunca llegaba al mínimo (#57).
    assert _buffer_size(max_candles=100, warmup=300) >= 300
    assert _buffer_size(max_candles=100, warmup=20) == 100


# ── Reconexión y errores de estrategia (#63) ────────────────────────────────

import asyncio
import json

import engine_rt
import pytest
import rt_stream
import shared_utils

MINUTE_MS = 60_000  # los timestamps de los tests son índices de vela de 1m: el motor exige velas contiguas


def _kline(ts: int, close: float = 100.0) -> str:
    c = str(close)
    return json.dumps({"k": {"t": ts * MINUTE_MS, "o": c, "h": c, "l": c, "c": c, "v": "1", "x": True}})


class _FakeWS:
    def __init__(self, messages):
        self._messages = messages

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc):
        return False

    def __aiter__(self):
        async def gen():
            for m in self._messages:
                yield m
        return gen()


class _Stop(Exception):
    pass


class _Strategy:
    WARMUP_PERIOD = 1

    def __init__(self, fail: bool = False):
        self.fail = fail
        self.calls = 0

    def get_warmup_period(self):
        return self.WARMUP_PERIOD

    def populate_indicators(self, df):
        self.calls += 1
        if self.fail:
            raise ValueError("bug de estrategia")
        return df

    def should_buy(self, row):
        return False

    def should_sell(self, row):
        return False


@pytest.fixture(autouse=True)
def _sin_red(monkeypatch):
    """Los tests no tocan el REST de Binance: sembrado y minutos sin vigilar, vacíos salvo que el test lo cambie."""
    monkeypatch.setattr(engine_rt, "fetch_recent_klines", lambda *a, **k: [])
    monkeypatch.setattr(shared_utils, "fetch_klines_since", lambda *a, **k: [])


def _run(monkeypatch, messages, strategy, sleeps):
    monkeypatch.setattr(engine_rt, "load_strategy_by_path", lambda *a, **k: strategy)
    monkeypatch.setattr(rt_stream.websockets, "connect", lambda url: _FakeWS(messages))

    async def fake_sleep(delay):
        sleeps.append(delay)
        if len(sleeps) >= 3:
            raise _Stop

    monkeypatch.setattr(engine_rt.asyncio, "sleep", fake_sleep)
    return asyncio.run(engine_rt.run_symbol("BTCUSDT", "1m", "x.py", 1000.0, 0.02, False))


def test_persistent_strategy_error_terminates_instead_of_reconnecting(monkeypatch):
    sleeps: list = []
    messages = [_kline(i) for i in range(engine_rt.MAX_STRATEGY_ERRORS)]

    with pytest.raises(engine_rt.StrategyFailure):
        _run(monkeypatch, messages, _Strategy(fail=True), sleeps)

    assert sleeps == []  # no hubo reconexiones


def test_clean_close_waits_before_reconnecting_with_growing_backoff(monkeypatch):
    sleeps: list = []

    with pytest.raises(_Stop):
        _run(monkeypatch, [], _Strategy(), sleeps)  # el stream cierra sin mensajes

    assert sleeps == [1, 2, 4]


def test_non_kline_messages_are_ignored(monkeypatch):
    sleeps: list = []
    messages = [json.dumps({"error": "x"}), _kline(1)]
    strategy = _Strategy()

    with pytest.raises(_Stop):
        _run(monkeypatch, messages, strategy, sleeps)

    assert strategy.calls == 3  # el kline se procesó en cada conexión: sin KeyError antes


# ── La estrategia se evalúa al cierre de la vela (#185) ───────────────────────────

def _tick(open_time: int, closed: bool, price: float = 100.0) -> str:
    """Tick de la vela `open_time` (en milésimas de vela: 1000 = vela 1, 2000 = vela 2...)."""
    p = str(price)
    return json.dumps({"k": {"t": open_time * 60, "o": p, "h": p, "l": p, "c": p, "v": "1", "x": closed}})


class _BuyAlways(_Strategy):
    """Alterna compra y venta en cada evaluación: cada evaluación emite una señal."""

    def __init__(self):
        super().__init__()
        self.evaluaciones = 0

    def populate_indicators(self, df):
        self.evaluaciones += 1
        return df

    def should_buy(self, row):
        return self.evaluaciones % 2 == 1

    def should_sell(self, row):
        return self.evaluaciones % 2 == 0

    def get_stop_loss(self, entry_price, row):
        return entry_price * 0.5

    def get_take_profit(self, entry_price, row):
        return entry_price * 2


def _signals_for(monkeypatch, capsys, messages):
    sleeps: list = []
    monkeypatch.setattr(engine_rt, "load_strategy_by_path", lambda *a, **k: _BuyAlways())
    monkeypatch.setattr(rt_stream.websockets, "connect", lambda url: _FakeWS(messages))

    async def fake_sleep(delay):
        sleeps.append(delay)
        raise _Stop

    monkeypatch.setattr(engine_rt.asyncio, "sleep", fake_sleep)
    with pytest.raises(_Stop):
        asyncio.run(engine_rt.run_symbol("BTCUSDT", "1m", "x.py", 1000.0, 0.02, False))
    lines = [ln for ln in capsys.readouterr().out.splitlines() if ln.startswith("SIGNAL")]
    return [json.loads(ln.split("\t", 1)[1])["timestamp"] // 60 for ln in lines]


# vela 1000: dos ticks y cierre; vela 2000: primer tick, cierre; vela 3000: primer tick (sin cerrar)
_STREAM = [_tick(1000, False), _tick(1000, False), _tick(1000, True),
           _tick(2000, False), _tick(2000, True), _tick(3000, False)]


def test_solo_se_evaluan_las_velas_cerradas(monkeypatch, capsys):
    assert _signals_for(monkeypatch, capsys, _STREAM) == [1000, 2000]


def test_un_signal_mode_en_el_payload_se_ignora(monkeypatch):
    payload = {"symbols": ["BTCUSDT"], "timeframe": "1m", "strategy_path": "x.py", "signal_mode": "both"}
    recibido: dict = {}

    async def fake_run_all(**kwargs):
        recibido.update(kwargs)

    monkeypatch.setattr(engine_rt, "open_raw_stdin", lambda: None)
    monkeypatch.setattr(engine_rt, "read_request_payload", lambda stream: payload)
    monkeypatch.setattr(engine_rt, "listen_java_messages", lambda *a: None)
    monkeypatch.setattr(engine_rt, "run_all", fake_run_all)
    engine_rt.main()

    assert recibido["symbols"] == ["BTCUSDT"] and "signal_mode" not in recibido


# ── Sembrado y huecos al (re)conectar (#63) ─────────────────────────────────

def test_al_conectar_el_buffer_se_siembra_y_la_estrategia_no_espera_al_calentamiento(monkeypatch):
    sleeps: list = []
    strategy = _Strategy()
    strategy.WARMUP_PERIOD = 5
    historico = [{"timestamp": t * MINUTE_MS, "open": 1.0, "high": 1.0, "low": 1.0, "close": 1.0, "volume": 1.0}
                 for t in range(1, 6)]
    monkeypatch.setattr(engine_rt, "fetch_recent_klines", lambda *a, **k: list(historico))

    with pytest.raises(_Stop):
        _run(monkeypatch, [_kline(6)], strategy, sleeps)

    assert strategy.calls == 3  # sin sembrar, 1 vela < WARMUP_PERIOD=5 y no se evaluaba nunca


def test_si_el_rest_falla_se_sigue_con_el_stream_pero_no_se_evalua(monkeypatch):
    sleeps: list = []
    strategy = _Strategy()

    def roto(*a, **k):
        raise OSError("sin red")

    monkeypatch.setattr(engine_rt, "fetch_recent_klines", roto)

    with pytest.raises(_Stop):
        _run(monkeypatch, [_kline(1)], strategy, sleeps)

    assert sleeps == [1, 1, 1]  # el stream se procesó igual en cada conexión: llegaron datos válidos
    assert strategy.calls == 0  # sin ponerse al día no se abre nada (#181)


# ── Stop y objetivo protegen la posición (gestión de riesgo) ────────────────

def _signals(monkeypatch, capsys, strategy, messages, open_position=None, is_real=False):
    monkeypatch.setattr(engine_rt, "load_strategy_by_path", lambda *a, **k: strategy)
    monkeypatch.setattr(rt_stream.websockets, "connect", lambda url: _FakeWS(messages))

    async def fake_sleep(delay):
        raise _Stop

    monkeypatch.setattr(engine_rt.asyncio, "sleep", fake_sleep)
    with pytest.raises(_Stop):
        asyncio.run(engine_rt.run_symbol("BTCUSDT", "1m", "x.py", 1000.0, 0.02, is_real,
                                         open_position=open_position))
    return [json.loads(ln.split("\t", 1)[1]) for ln in capsys.readouterr().out.splitlines()
            if ln.startswith("SIGNAL")]


class _SoloCompra(_Strategy):
    def __init__(self, stop=95.0, tp=110.0):
        super().__init__()
        self._levels = (stop, tp)

    def should_buy(self, row):
        return True

    def get_stop_loss(self, entry_price, row):
        return self._levels[0]

    def get_take_profit(self, entry_price, row):
        return self._levels[1]


def test_el_buy_lleva_stop_y_objetivo(monkeypatch, capsys):
    senales = _signals(monkeypatch, capsys, _SoloCompra(), [_tick(1000, True, 100.0)])

    assert senales[0]["action"] == "BUY"
    assert senales[0]["stop_loss"] == "95.0" and senales[0]["take_profit"] == "110.0"


def test_sin_stop_valido_no_se_compra(monkeypatch, capsys):
    senales = _signals(monkeypatch, capsys, _SoloCompra(stop=120.0), [_tick(1000, True, 100.0)])

    assert senales == []


def test_si_el_precio_toca_el_stop_sale_aunque_la_vela_no_haya_cerrado(monkeypatch, capsys):
    mensajes = [_tick(1000, True, 100.0), _tick(2000, False, 94.0)]

    senales = _signals(monkeypatch, capsys, _SoloCompra(), mensajes)

    assert [(s["action"], s["reason"]) for s in senales] == [("BUY", "SIGNAL"), ("SELL", "STOP")]
    assert senales[1]["price"] == "94.0"


def test_el_objetivo_sale_a_su_precio(monkeypatch, capsys):
    mensajes = [_tick(1000, True, 100.0), _tick(2000, False, 112.0)]

    senales = _signals(monkeypatch, capsys, _SoloCompra(), mensajes)

    assert (senales[1]["action"], senales[1]["reason"], senales[1]["price"]) == ("SELL", "TARGET", "110.0")


def test_con_posicion_abierta_no_se_vuelve_a_comprar(monkeypatch, capsys):
    mensajes = [_tick(1000, True, 100.0), _tick(2000, True, 101.0)]

    senales = _signals(monkeypatch, capsys, _SoloCompra(), mensajes)

    assert [s["action"] for s in senales] == ["BUY"]


def test_una_posicion_abierta_al_arrancar_tambien_esta_protegida(monkeypatch, capsys):
    posicion = {"stop": 95.0, "take_profit": 110.0}

    senales = _signals(monkeypatch, capsys, _Strategy(), [_tick(1000, False, 90.0)], open_position=posicion)

    assert [(s["action"], s["reason"]) for s in senales] == [("SELL", "STOP")]


class _SoloCorto(_SoloCompra):
    allow_short = True

    def should_buy(self, row):
        return False

    def should_short(self, row):
        return True

    def should_cover(self, row):
        return False

    def get_short_stop_loss(self, entry_price, row):
        return 105.0

    def get_short_take_profit(self, entry_price, row):
        return 90.0


def test_el_short_lleva_stop_por_encima_y_se_cubre_con_cover(monkeypatch, capsys):
    mensajes = [_tick(1000, True, 100.0), _tick(2000, False, 106.0)]

    senales = _signals(monkeypatch, capsys, _SoloCorto(), mensajes)

    assert [(s["action"], s["reason"]) for s in senales] == [("SHORT", "SIGNAL"), ("COVER", "STOP")]
    assert senales[0]["stop_loss"] == "105.0" and senales[0]["take_profit"] == "90.0"


def test_el_objetivo_de_un_corto_se_cubre_a_su_precio(monkeypatch, capsys):
    mensajes = [_tick(1000, True, 100.0), _tick(2000, False, 85.0)]

    senales = _signals(monkeypatch, capsys, _SoloCorto(), mensajes)

    assert (senales[1]["action"], senales[1]["reason"], senales[1]["price"]) == ("COVER", "TARGET", "90.0")


def test_sin_allow_short_no_se_emite_short(monkeypatch, capsys):
    estrategia = _SoloCorto()
    estrategia.allow_short = False

    assert _signals(monkeypatch, capsys, estrategia, [_tick(1000, True, 100.0)]) == []


class _GiroLargoACorto(_SoloCorto):
    """Con un largo abierto, la venta llega junto a la señal de corto: se cierra y se gira."""

    def should_sell(self, row):
        return True


def test_un_giro_de_largo_a_corto_emite_sell_y_short_seguidos(monkeypatch, capsys):
    posicion = {"stop": 90.0, "take_profit": 120.0, "side": "LONG"}

    senales = _signals(monkeypatch, capsys, _GiroLargoACorto(), [_tick(1000, True, 100.0)], open_position=posicion)

    assert [s["action"] for s in senales] == ["SELL", "SHORT"]
    assert senales[1]["stop_loss"] == "105.0"


# ── Tras un stop u objetivo no se reentra en la misma vela, como en el backtest (#157) ──

@pytest.mark.parametrize(("precio", "motivo"), [(94.0, "STOP"), (112.0, "TARGET")])
def test_no_se_reentra_en_la_vela_del_stop_o_del_objetivo(monkeypatch, capsys, precio, motivo):
    mensajes = [_tick(2000, False), _tick(2000, False, precio), _tick(2000, True),
                _tick(3000, False), _tick(3000, True)]

    senales = _signals(monkeypatch, capsys, _SoloCompra(), mensajes, {"stop": 95.0, "take_profit": 110.0})

    assert [(s["action"], s["reason"], s["timestamp"] // 60) for s in senales] == [
        ("SELL", motivo, 2000), ("BUY", "SIGNAL", 3000)]


def test_un_corto_tampoco_reentra_en_la_vela_de_su_stop(monkeypatch, capsys):
    mensajes = [_tick(2000, False, 106.0), _tick(2000, True), _tick(3000, True)]
    posicion = {"stop": 105.0, "take_profit": 90.0, "side": "SHORT"}

    senales = _signals(monkeypatch, capsys, _SoloCorto(), mensajes, posicion)

    assert [(s["action"], s["timestamp"] // 60) for s in senales] == [("COVER", 2000), ("SHORT", 3000)]


def _vela(i, low=100.0):
    return {"timestamp": i * MINUTE_MS, "open": 100.0, "high": 100.0, "low": low, "close": 100.0, "volume": 1.0}


def _signals_con_reconexion(monkeypatch, capsys, sembrados, conexiones, open_position=None):
    """(acción, vela) de cada señal; cada conexión usa su sembrado REST y el motor para al acabarse la última."""
    siembra, mensajes = iter(sembrados), iter(conexiones)
    ultima: list = []  # lo que el REST sabe en cada momento: el último sembrado pedido

    def sembrar(*a, **k):
        ultima[:] = next(siembra)
        return list(ultima)

    monkeypatch.setattr(shared_utils, "fetch_klines_since",
                        lambda symbol, since: [c for c in ultima if c["timestamp"] >= since - since % MINUTE_MS])
    monkeypatch.setattr(engine_rt, "load_strategy_by_path", lambda *a, **k: _SoloCompra())
    monkeypatch.setattr(engine_rt, "fetch_recent_klines", sembrar)
    monkeypatch.setattr(rt_stream.websockets, "connect", lambda url: _FakeWS(next(mensajes)))
    cortes: list = []

    async def fake_sleep(delay):
        cortes.append(delay)
        if len(cortes) == len(conexiones):
            raise _Stop

    monkeypatch.setattr(engine_rt.asyncio, "sleep", fake_sleep)
    with pytest.raises(_Stop):
        asyncio.run(engine_rt.run_symbol("BTCUSDT", "1m", "x.py", 1000.0, 0.02, False,
                                         open_position=open_position))
    senales = [json.loads(ln.split("\t", 1)[1]) for ln in capsys.readouterr().out.splitlines()
               if ln.startswith("SIGNAL")]
    return [(s["action"], s["timestamp"] // MINUTE_MS) for s in senales], [s.get("occurred_at") for s in senales]


def test_no_se_reentra_en_la_vela_perdida_en_la_que_salto_el_stop(monkeypatch, capsys):
    """Tras reconectar, el REST ya da la vela 2 por cerrada y su mensaje de cierre llega después del sembrado."""
    senales, saltadas = _signals_con_reconexion(
        monkeypatch, capsys, [[_vela(1)], [_vela(1), _vela(2, low=94.0)]],
        [[_tick(2000, False)], [_tick(2000, True), _tick(3000, True)]], {"stop": 95.0, "take_profit": 110.0})

    assert senales == [("SELL", 2), ("BUY", 3)]
    # solo la salida que pasó sin mirar dice cuándo saltó: Java cierra con esa fecha (#181)
    assert saltadas == [2 * MINUTE_MS, None]


# ── Al reconectar, el rango anterior a la entrada no cuenta, como en el backtest (#160) ──

def test_al_reconectar_no_salta_el_stop_por_el_rango_de_la_vela_de_entrada(monkeypatch, capsys):
    """Compra al cierre de la vela 2: su mínimo es anterior a la compra. El de la 3, perdida, sí cuenta."""
    senales, _ = _signals_con_reconexion(
        monkeypatch, capsys, [[_vela(1)], [_vela(1), _vela(2, low=94.0), _vela(3, low=94.0)]],
        [[_tick(2000, True)], [_tick(4000, False)]])

    # y como el cierre de la 3 se perdió, al volver se valora otra vez y la estrategia recompra (#181)
    assert senales == [("BUY", 2), ("SELL", 3), ("BUY", 4)]



# ── Un pico que toca el stop entre dos mensajes (#185) ──────────────────────

def _pico(vela: int, high: float = 100.0, low: float = 100.0) -> str:
    """Mensaje con el precio en 100 y el rango que lleve la vela."""
    return json.dumps({"k": {"t": vela * MINUTE_MS, "o": "100", "h": str(high), "l": str(low), "c": "100",
                             "v": "1", "x": False}})


def _cierre(vela: int, low: float = 100.0) -> str:
    return json.dumps({"k": {"t": vela * MINUTE_MS, "o": "100", "h": "100", "l": str(low), "c": "100",
                             "v": "1", "x": True}})


def test_un_pico_que_toca_el_stop_entre_dos_mensajes_vende_al_precio_del_stop(monkeypatch, capsys):
    mensajes = [_cierre(1), _pico(2, low=99.0), _pico(2, low=94.0)]

    senales = _signals(monkeypatch, capsys, _SoloCompra(), mensajes)

    assert [(s["action"], s["reason"], s["price"]) for s in senales] == [
        ("BUY", "SIGNAL", "100"), ("SELL", "STOP", "95.0")]


def test_un_pico_anterior_a_la_compra_no_la_cierra(monkeypatch, capsys):
    mensajes = [_cierre(1, low=94.0), _pico(1, low=94.0)]

    assert [s["action"] for s in _signals(monkeypatch, capsys, _SoloCompra(), mensajes)] == ["BUY"]


def test_un_pico_que_solo_toca_el_objetivo_no_vende(monkeypatch, capsys):
    mensajes = [_cierre(1), _pico(2), _pico(2, high=112.0)]

    assert [s["action"] for s in _signals(monkeypatch, capsys, _SoloCompra(), mensajes)] == ["BUY"]


def test_en_un_corto_el_pico_hasta_el_stop_lo_cubre(monkeypatch, capsys):
    mensajes = [_cierre(1), _pico(2), _pico(2, high=106.0)]

    senales = _signals(monkeypatch, capsys, _SoloCorto(), mensajes)

    assert [(s["action"], s["reason"], s["price"]) for s in senales] == [
        ("SHORT", "SIGNAL", "100"), ("COVER", "STOP", "105.0")]


def test_en_real_los_picos_no_se_miran(monkeypatch, capsys):
    mensajes = [_pico(2), _pico(2, low=94.0)]

    senales = _signals(monkeypatch, capsys, _Strategy(), mensajes, {"stop": 95.0, "take_profit": 110.0},
                       is_real=True)

    assert senales == []


# ── Avisos de Java (#187) ────────────────────────────────────────────────────

def test_run_all_deja_un_aviso_inicial_por_cada_ultimo_stop(monkeypatch):
    recibido: dict = {}

    async def fake_run_symbol(symbol, *args, updates=None, **kwargs):
        recibido[symbol] = dict(updates)

    async def sin_latido(watched, sin_externos):
        return None

    monkeypatch.setattr(engine_rt, "run_symbol", fake_run_symbol)
    monkeypatch.setattr(engine_rt, "load_strategy_by_path", lambda *a, **k: _Strategy())
    monkeypatch.setattr(engine_rt, "emit_heartbeats", sin_latido)
    posicion = {"stop": 95.0, "take_profit": 110.0, "side": "LONG"}
    nuevo = {"symbol": "SOLUSDT", "position": None, "stopped_at": 9}  # llegado por stdin antes de arrancar

    asyncio.run(engine_rt.run_all(
        ["BTCUSDT", "ETHUSDT", "SOLUSDT"], "1m", "x.py", 1000.0, 0.02, False, open_positions={"BTCUSDT": posicion},
        last_stops={"BTCUSDT": 1, "ETHUSDT": 2, "SOLUSDT": 3}, updates={"SOLUSDT": nuevo}))

    assert recibido["BTCUSDT"] == {
        "BTCUSDT": {"symbol": "BTCUSDT", "position": posicion, "stopped_at": 1},
        "ETHUSDT": {"symbol": "ETHUSDT", "position": None, "stopped_at": 2},
        "SOLUSDT": nuevo,
    }


def test_main_escucha_stdin_despues_de_la_configuracion(monkeypatch):
    payload = {"symbols": ["BTCUSDT"], "timeframe": "1m", "strategy_path": "x.py",
               "last_stops": {"BTCUSDT": 5}}
    canal = object()
    escucha: list = []
    recibido: dict = {}

    async def fake_run_all(**kwargs):
        recibido.update(kwargs)

    monkeypatch.setattr(engine_rt, "open_raw_stdin", lambda: canal)
    monkeypatch.setattr(engine_rt, "read_request_payload", lambda stream: payload if stream is canal else None)
    monkeypatch.setattr(engine_rt, "listen_java_messages", lambda s, u, a: escucha.append((s, u)))
    monkeypatch.setattr(engine_rt, "run_all", fake_run_all)
    engine_rt.main()

    assert recibido["last_stops"] == {"BTCUSDT": 5}
    assert escucha[0][0] is canal
    assert escucha[0][1] is recibido["updates"]
