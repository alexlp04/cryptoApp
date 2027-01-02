"""test_binance_faults.py — Qué hacen el REST y el stream de velas cuando Binance falla.

Se levanta un Binance de mentira (tests/fake_binance.py) y se le pasan los motores de verdad: nada de
mocks de requests ni de websockets. Cada test es un fallo que en producción acabará pasando.
"""
from __future__ import annotations

import asyncio
import functools
import itertools
import json
import socket
from collections import deque

import engine_ai_rt
import engine_rt
import pytest
import requests
import rt_stream
import shared_utils
from fake_binance import BASE, Close, Drop, FakeRest, FakeWs, Hang, Reply, Send, Wait, klines, tick
from strategies.BaseStrategy import BaseStrategy

MINUTE = 60_000


def _sin_huecos(buffer) -> bool:
    stamps = [c["timestamp"] for c in buffer]
    return all(b - a == MINUTE for a, b in itertools.pairwise(stamps))


@pytest.fixture(autouse=True)
def _tiempos_cortos(monkeypatch):
    monkeypatch.setattr(shared_utils, "KLINES_MAX_WAIT_SECONDS", 0.01)
    monkeypatch.setattr(shared_utils, "KLINES_TIMEOUT_SECONDS", 0.4)
    monkeypatch.setattr(rt_stream, "STALE_AFTER_SECONDS", 0.4)
    monkeypatch.setattr(rt_stream, "INITIAL_RETRY_DELAY", 0.02)
    monkeypatch.setattr(rt_stream, "MAX_RETRY_DELAY", 0.1)


def _rest(monkeypatch, *script: Reply, fallback: Reply | None = None) -> FakeRest:
    rest = FakeRest(list(script), fallback or Reply(body=klines(0, 3)))
    monkeypatch.setattr(shared_utils, "KLINES_URL", rest.url)
    return rest


# ───────────────────────────── REST: /klines ─────────────────────────────

def test_un_429_con_retry_after_se_reintenta_y_acaba_dando_las_velas(monkeypatch):
    with _rest(monkeypatch, Reply(429, {"code": -1003, "msg": "Too many requests"}, {"Retry-After": "0"})) as rest:
        velas = shared_utils.fetch_recent_klines("BTCUSDT", "1m", 3)

    assert [v["timestamp"] for v in velas] == [BASE + i * MINUTE for i in range(3)]
    assert len(rest.requests) == 2


@pytest.mark.parametrize("status", [500, 502, 503, 504])
def test_los_errores_de_servidor_se_reintentan(monkeypatch, status):
    with _rest(monkeypatch, Reply(status, "<html>maintenance</html>"), Reply(status, "")) as rest:
        velas = shared_utils.fetch_recent_klines("BTCUSDT", "1m", 3)

    assert len(velas) == 3
    assert len(rest.requests) == 3


def test_un_baneo_418_que_no_se_levanta_acaba_en_error_tras_los_intentos(monkeypatch):
    ban = Reply(418, {"code": -1003, "msg": "banned"}, {"Retry-After": "0"})
    with _rest(monkeypatch, fallback=ban) as rest, pytest.raises(requests.exceptions.HTTPError):
        shared_utils.fetch_recent_klines("BTCUSDT", "1m", 3)

    assert len(rest.requests) == shared_utils.KLINES_ATTEMPTS


def test_un_simbolo_invalido_no_se_reintenta(monkeypatch):
    invalido = Reply(400, {"code": -1121, "msg": "Invalid symbol."})
    with _rest(monkeypatch, fallback=invalido) as rest, pytest.raises(requests.exceptions.HTTPError):
        shared_utils.fetch_recent_klines("NOEXISTE", "1m", 3)

    assert len(rest.requests) == 1


@pytest.mark.parametrize("cuerpo", ["<html>Access denied</html>", '[[1, "1", "2"', "", '{"code":-1,"msg":"x"}'])
def test_un_cuerpo_que_no_es_la_lista_de_velas_se_reintenta(monkeypatch, cuerpo):
    with _rest(monkeypatch, Reply(200, cuerpo)) as rest:
        velas = shared_utils.fetch_recent_klines("BTCUSDT", "1m", 3)

    assert len(velas) == 3
    assert len(rest.requests) == 2


def test_un_servidor_que_tarda_mas_que_el_timeout_se_reintenta(monkeypatch):
    with _rest(monkeypatch, Reply(200, klines(0, 3), delay=1.0)) as rest:
        velas = shared_utils.fetch_recent_klines("BTCUSDT", "1m", 3)

    assert len(velas) == 3
    assert len(rest.requests) == 2


def test_sin_servidor_el_error_llega_al_llamador_tras_los_intentos(monkeypatch):
    monkeypatch.setattr(shared_utils, "KLINES_URL", "http://127.0.0.1:1/api/v3/klines")  # puerto sin escuchar
    with pytest.raises(requests.exceptions.ConnectionError):
        shared_utils.fetch_recent_klines("BTCUSDT", "1m", 3)


def test_un_calentamiento_de_mas_de_1000_velas_se_pide_por_paginas(monkeypatch):
    paginas = [Reply(body=klines(500, 1000)), Reply(body=klines(0, 500))]
    with _rest(monkeypatch, *paginas) as rest:
        velas = shared_utils.fetch_recent_klines("BTCUSDT", "1m", 1500)

    assert [v["timestamp"] for v in velas] == [BASE + i * MINUTE for i in range(1500)]
    assert [r["limit"] for r in rest.requests] == ["1000", "500"]
    assert rest.requests[1]["endTime"] == str(BASE + 500 * MINUTE - 1)


def test_si_el_rest_no_responde_el_sembrado_lo_dice_y_no_toca_el_buffer(monkeypatch):
    buffer = deque([{"timestamp": BASE, "open": 1, "high": 1, "low": 1, "close": 1, "volume": 1}])
    with _rest(monkeypatch, fallback=Reply(503, "")):
        ok = asyncio.run(shared_utils.seed_buffer(buffer, "BTCUSDT", "1m", 10))

    assert ok is False
    assert len(buffer) == 1


# ─────────────────────────── WebSocket: el stream ───────────────────────────

async def _collect(n: int, ws_server: FakeWs, buffer: deque | None = None, timeout: float = 15.0,
                   watched: dict | None = None):
    """Recoge n eventos del stream real, metiendo cada vela en el buffer como hacen los motores."""
    buf = buffer if buffer is not None else deque(maxlen=500)
    events: list = []

    async def run() -> None:
        async for event in rt_stream.kline_events("BTCUSDT", "1m", buf, 100, shared_utils.fetch_recent_klines,
                                                  {} if watched is None else watched):
            shared_utils.upsert_candle(buf, {"timestamp": int(event.k["t"]), "open": 1.0, "high": 1.0,
                                             "low": 1.0, "close": 1.0, "volume": 1.0})
            events.append(event)
            if len(events) >= n:
                return

    await asyncio.wait_for(run(), timeout)
    return events, buf


def _stream(monkeypatch, sessions, n, rest_script=(), rest_fallback=None, buffer=None):
    """Arranca REST y WebSocket falsos y devuelve (eventos, buffer, servidor ws)."""
    rest = _rest(monkeypatch, *rest_script, fallback=rest_fallback)

    async def main():
        async with FakeWs(sessions) as ws:
            monkeypatch.setattr(shared_utils, "WS_BASE_URL", ws.base_url)
            events, buf = await _collect(n, ws, buffer)
            return events, buf, ws

    with rest:
        return asyncio.run(main())


def test_tras_un_corte_brusco_reconecta_y_sigue_dando_velas(monkeypatch):
    sesiones = [[Send(tick(0)), Send(tick(1)), Drop()], [Send(tick(2)), Send(tick(3))]]

    events, _, ws = _stream(monkeypatch, sesiones, 4)

    assert [int(e.k["t"]) for e in events] == [BASE + i * MINUTE for i in range(4)]
    assert ws.connections == 2


def test_el_cierre_ordenado_del_servidor_cada_24h_reconecta_enseguida(monkeypatch):
    sesiones = [[Send(tick(0)), Close()], [Send(tick(1))]]

    events, _, ws = _stream(monkeypatch, sesiones, 2)

    assert len(events) == 2 and ws.connections == 2


def test_un_codigo_de_cierre_de_error_tambien_reconecta(monkeypatch):
    sesiones = [[Send(tick(0)), Close(code=1011)], [Send(tick(1))]]

    events, _, ws = _stream(monkeypatch, sesiones, 2)

    assert len(events) == 2 and ws.connections == 2


def test_un_stream_conectado_pero_en_silencio_se_da_por_muerto_y_reconecta(monkeypatch):
    sesiones = [[Hang()], [Send(tick(0))]]

    events, _, ws = _stream(monkeypatch, sesiones, 1)

    assert len(events) == 1 and ws.connections == 2


def test_los_mensajes_basura_se_ignoran_sin_reconectar(monkeypatch):
    basura = [Send("esto no es json"), Send("[1, 2, 3]"), Send(json.dumps({"result": None, "id": 1})),
              Send(json.dumps({"k": {"t": 1}})), Send(json.dumps({"k": "no soy un dict"})),
              Send(json.dumps({"error": {"code": 2, "msg": "Invalid request"}}))]

    events, _, ws = _stream(monkeypatch, [[*basura, Send(tick(0))]], 1)

    assert len(events) == 1 and ws.connections == 1


def test_una_vela_retrasada_de_otra_anterior_se_descarta(monkeypatch):
    sesiones = [[Send(tick(5)), Send(tick(4)), Send(tick(5, price=101))]]

    events, buf, _ = _stream(monkeypatch, sesiones, 2, rest_fallback=Reply(body=[]))

    assert [int(e.k["t"]) for e in events] == [BASE + 5 * MINUTE] * 2
    assert [c["timestamp"] for c in buf] == [BASE + 5 * MINUTE]


def _anotar_esperas(monkeypatch, cuantas: int) -> list[float]:
    """Apunta las esperas entre reconexiones, sin esperarlas, y corta el stream al llegar a `cuantas`."""
    esperas: list[float] = []
    real_sleep = asyncio.sleep

    async def sleep(delay, result=None):
        if delay > rt_stream.MAX_RETRY_DELAY:  # no es del stream (el keepalive de websockets)
            return await real_sleep(delay, result)
        esperas.append(delay)
        if len(esperas) >= cuantas:
            raise asyncio.CancelledError
        await real_sleep(0)
        return result

    monkeypatch.setattr(rt_stream.asyncio, "sleep", sleep)
    return esperas


def test_sin_servidor_reintenta_con_espera_creciente_y_sin_caerse(monkeypatch):
    monkeypatch.setattr(shared_utils, "WS_BASE_URL", "ws://127.0.0.1:1/ws")  # puerto cerrado
    esperas = _anotar_esperas(monkeypatch, 4)

    with _rest(monkeypatch), pytest.raises(asyncio.CancelledError):
        asyncio.run(_collect(1, None))

    assert esperas == [0.02, 0.04, 0.08, 0.1]  # dobla hasta el tope


def test_si_se_agota_el_tiempo_al_conectar_la_espera_crece_y_no_se_confunde_con_silencio(monkeypatch, caplog):
    connect = functools.partial(rt_stream.websockets.connect, open_timeout=0.05)
    monkeypatch.setattr(rt_stream.websockets, "connect", connect)
    esperas = _anotar_esperas(monkeypatch, 3)

    # acepta la conexión TCP pero nunca contesta al saludo del WebSocket
    with socket.create_server(("127.0.0.1", 0)) as mudo:
        monkeypatch.setattr(shared_utils, "WS_BASE_URL", f"ws://127.0.0.1:{mudo.getsockname()[1]}/ws")
        recogida = _collect(1, None)
        with _rest(monkeypatch), pytest.raises(asyncio.CancelledError):
            asyncio.run(recogida)

    assert esperas == [0.02, 0.04, 0.08]
    assert "Sin conexión con Binance" in caplog.text
    assert "sin datos" not in caplog.text


def test_varios_silencios_seguidos_reconectan_siempre_con_la_espera_inicial(monkeypatch):
    esperas = _anotar_esperas(monkeypatch, 3)
    sesiones = [[Hang()], [Hang()], [Hang()]]

    with pytest.raises(asyncio.CancelledError):
        _stream(monkeypatch, sesiones, 1)

    assert esperas == [0.02, 0.02, 0.02]


def test_al_reconectar_se_resiembra_y_se_entregan_las_velas_que_se_perdieron(monkeypatch):
    # velas 0-2 al conectar; el stream cae viendo la 3; al volver el REST ya trae hasta la 5
    sesiones = [[Send(tick(3, closed=False)), Send(tick(3, closed=False)), Drop()], [Send(tick(6))]]
    rest = [Reply(body=klines(0, 3)), Reply(body=klines(0, 6)), Reply(body=klines(3, 4))]

    events, buf, _ = _stream(monkeypatch, sesiones, 3, rest_script=rest)

    assert events[0].missed == []
    assert [c["timestamp"] for c in events[2].missed] == [BASE + i * MINUTE for i in (3, 4, 5, 6)]  # de 1 minuto
    assert events[2].lost_close and events[2].caught_up
    assert _sin_huecos(buf)
    assert [c["timestamp"] for c in buf][-1] == BASE + 6 * MINUTE


def test_si_el_rest_falla_al_resembrar_se_reintenta_pasada_una_espera_aunque_sea_la_misma_vela(monkeypatch):
    monkeypatch.setattr(rt_stream, "CATCH_UP_RETRY_SECONDS", 0.2)
    monkeypatch.setattr(rt_stream, "STALE_AFTER_SECONDS", 5.0)
    mensaje = Send(tick(3, closed=False))
    sesiones = [[mensaje, Drop()], [mensaje, Wait(0.5), mensaje]]
    rest = [Reply(body=klines(0, 3))] + [Reply(503, "")] * shared_utils.KLINES_ATTEMPTS + [
        Reply(body=klines(0, 3)), Reply(body=klines(3, 1))]

    events, buf, _ = _stream(monkeypatch, sesiones, 3, rest_script=rest)

    assert (events[1].caught_up, events[1].missed) == (False, [])  # aún sin poder resembrar
    assert events[2].caught_up
    assert [c["timestamp"] for c in events[2].missed] == [BASE + 3 * MINUTE]
    assert _sin_huecos(buf)


# ─────────────────────────── El motor, de punta a punta ───────────────────────────

class _Strategy:
    WARMUP_PERIOD = 1

    def __init__(self) -> None:
        self.calls = 0

    def get_warmup_period(self):
        return self.WARMUP_PERIOD

    def populate_indicators(self, df):
        self.calls += 1
        return df

    def should_buy(self, row):
        return False

    def should_sell(self, row):
        return False


def _run_engine(monkeypatch, capsys, sessions, rest_script, strategy, open_position=None, seconds=3.0,
                rest_fallback=None):
    """Corre engine_rt.run_symbol contra el Binance falso `seconds` segundos y devuelve las señales emitidas."""
    monkeypatch.setattr(engine_rt, "load_strategy_by_path", lambda *a, **k: strategy)

    async def main():
        async with FakeWs(sessions) as ws:
            monkeypatch.setattr(shared_utils, "WS_BASE_URL", ws.base_url)
            with pytest.raises(asyncio.TimeoutError):
                await asyncio.wait_for(
                    engine_rt.run_symbol("BTCUSDT", "1m", "x.py", 1000.0, 0.02, False,
                                         open_position=open_position), seconds)

    with _rest(monkeypatch, *rest_script, fallback=rest_fallback):
        asyncio.run(main())
    lines = [ln for ln in capsys.readouterr().out.splitlines() if ln.startswith("SIGNAL")]
    return [json.loads(ln.split("\t", 1)[1]) for ln in lines]


def test_un_stop_tocado_mientras_el_stream_estaba_caido_cierra_la_posicion_al_volver(monkeypatch, capsys):
    # posición larga con stop 95; el stream cae en la vela 3 y en la 4 el mínimo fue 90
    sesiones = [[Send(tick(3, closed=False)), Drop()], [Send(tick(6, closed=False))]]
    rest = [Reply(body=klines(0, 3)), Reply(body=klines(0, 6)), Reply(body=klines(3, 4, lows={4: 90}))]

    senales = _run_engine(monkeypatch, capsys, sesiones, rest, _Strategy(),
                          open_position={"side": "BUY", "stop": 95.0, "take_profit": 110.0})

    assert [(s["action"], s["reason"]) for s in senales] == [("SELL", "STOP")]
    assert senales[0]["timestamp"] == BASE + 4 * MINUTE  # la vela en la que saltó, no la de hoy
    assert float(senales[0]["price"]) == 95.0


def test_con_la_posicion_a_salvo_no_se_emite_nada_al_volver(monkeypatch, capsys):
    sesiones = [[Send(tick(3, closed=False)), Drop()], [Send(tick(6, closed=False))]]
    rest = [Reply(body=klines(0, 3)), Reply(body=klines(0, 6))]

    senales = _run_engine(monkeypatch, capsys, sesiones, rest, _Strategy(),
                          open_position={"side": "BUY", "stop": 95.0, "take_profit": 110.0})

    assert senales == []


_LARGO = {"side": "BUY", "stop": 95.0, "take_profit": 110.0}


def test_con_dos_cortes_seguidos_no_se_olvida_el_stop_que_salto_en_el_primero(monkeypatch, capsys):
    # #170: la segunda conexión resiembra (velas 3-5) y cae antes de dar un solo mensaje
    sesiones = [[Send(tick(3, closed=False)), Drop()], [Wait(0.1), Drop()], [Send(tick(7, closed=False))]]
    rest = [Reply(body=klines(0, 3)), Reply(body=klines(0, 6)), Reply(body=klines(0, 7)),
            Reply(body=klines(3, 5, lows={4: 90}))]

    senales = _run_engine(monkeypatch, capsys, sesiones, rest, _Strategy(), open_position=_LARGO)

    assert [(s["reason"], s["timestamp"]) for s in senales] == [("STOP", BASE + 4 * MINUTE)]


def test_si_el_rest_tarda_varias_velas_en_volver_se_revisan_todas(monkeypatch, capsys):
    # #170: el sembrado falla al reconectar y otra vez en la vela 6; lo logra en la 7
    monkeypatch.setattr(rt_stream, "CATCH_UP_RETRY_SECONDS", 0.2)
    monkeypatch.setattr(rt_stream, "STALE_AFTER_SECONDS", 5.0)
    sesiones = [[Send(tick(3, closed=False)), Drop()],
                [Send(tick(5, closed=False)), Send(tick(5)), Wait(0.5), Send(tick(6, closed=False)), Send(tick(6)),
                 Wait(0.5), Send(tick(7, closed=False))]]
    rest = [Reply(body=klines(0, 3)), *[Reply(503, "")] * (2 * shared_utils.KLINES_ATTEMPTS),
            Reply(body=klines(0, 7)), Reply(body=klines(3, 5, lows={4: 90}))]

    senales = _run_engine(monkeypatch, capsys, sesiones, rest, _Strategy(), open_position=_LARGO)

    assert [(s["reason"], s["timestamp"]) for s in senales] == [("STOP", BASE + 4 * MINUTE)]


def test_un_corte_nada_mas_arrancar_no_revisa_velas_anteriores_al_arranque(monkeypatch, capsys):
    # #170: la vela 2 ya estaba cerrada al arrancar; puede ser la de la compra, y su mínimo es anterior a ella
    sesiones = [[Wait(0.1), Drop()], [Send(tick(3, closed=False))]]
    rest = [Reply(body=klines(0, 3, lows={2: 90}))] * 2

    assert _run_engine(monkeypatch, capsys, sesiones, rest, _Strategy(), open_position=_LARGO) == []


def test_si_no_se_puede_resembrar_tras_un_corte_el_motor_no_evalua_la_estrategia(monkeypatch, capsys):
    # el REST no vuelve tras la caída: la vela 4 se perdió y el buffer salta de la 3 a la 5
    sesiones = [[Send(tick(3)), Drop()], [Send(tick(5))]]
    rest = [Reply(body=klines(0, 3))]
    estrategia = _Strategy()

    _run_engine(monkeypatch, capsys, sesiones, rest, estrategia, rest_fallback=Reply(503, ""))

    assert estrategia.calls == 1  # solo la vela 3, antes del corte


# ─────────────────── Al volver de un corte, en los dos motores (#181) ───────────────────

H12 = 43_200_000
_CORTO = {"side": "SHORT", "stop": 105.0, "take_profit": 90.0}
#: Se ve la vela 3 a medias, se corta y se vuelve en la 6: las velas 3, 4 y 5 cerraron sin verlas.
_CORTE = [[Send(tick(3, closed=False)), Drop()], [Send(tick(6, closed=False))]]


def _hora(i: int, closed: bool = False, step: int = MINUTE) -> int:
    """Hora vigilada tras el mensaje de la vela i (tick() manda E un segundo después de abrir)."""
    return BASE + (i + 1) * step if closed else BASE + i * step + 1000


def _rest_del_corte(**minutos) -> list[Reply]:
    """Sembrado al conectar, sembrado al reconectar y velas de 1 minuto desde la 3."""
    return [Reply(body=klines(0, 3)), Reply(body=klines(0, 6)), Reply(body=klines(3, 4, **minutos))]


class _Senal(_Strategy):
    """Compra cuando el cierre llega a `compra_desde` (None: nunca). Stop a -5 % y objetivo a +10 %."""

    def __init__(self, compra_desde: float | None = None) -> None:
        super().__init__()
        self.compra_desde = compra_desde

    def get_name(self):
        return "Senal"

    def should_buy(self, row):
        return self.compra_desde is not None and row["close"] >= self.compra_desde

    def get_stop_loss(self, entry_price, row):
        return entry_price * 0.95

    def get_take_profit(self, entry_price, row):
        return entry_price * 1.1


@pytest.fixture(params=["clasico", "ia"])
def motor(request, monkeypatch):
    """(módulo, argumentos propios de run_symbol). La IA "predice" lo que diga la estrategia sobre la última vela."""
    if request.param == "clasico":
        return engine_rt, ()

    def predice(df_buffer, strategy, *_):
        return "BUY" if strategy.should_buy(df_buffer[-1]) else None

    monkeypatch.setattr(engine_ai_rt, "load_model", lambda *a: (object(), "ml_standard", None))
    monkeypatch.setattr(engine_ai_rt, "_decide_action", predice)
    monkeypatch.setattr(engine_ai_rt, "MIN_WARMUP_CANDLES", 1)
    return engine_ai_rt, ("xgb",)


def _correr(monkeypatch, capsys, motor, sessions, rest_script, strategy=None, hasta=None, open_position=None,
            is_real=False, watched=None, timeframe="1m", rest_fallback=None, updates=None, avisos=()):
    """Corre el motor hasta que la hora vigilada llegue a `hasta` y devuelve (señales, peticiones REST).

    Sin `hasta` (casos en los que no debe avanzar) corre 0,6 s.
    avisos: [(hora, aviso)]; cada aviso de Java se deja cuando la hora vigilada llega a la suya.
    """
    modulo, propios = motor
    strategy = strategy or _Senal()
    watched = {} if watched is None else watched
    updates = {} if updates is None else updates
    monkeypatch.setattr(modulo, "load_strategy_by_path", lambda *a, **k: strategy)

    async def main():
        async with FakeWs(sessions) as ws:
            monkeypatch.setattr(shared_utils, "WS_BASE_URL", ws.base_url)
            task = asyncio.ensure_future(modulo.run_symbol(
                "BTCUSDT", timeframe, "x.py", *propios, 1000.0, 0.02, is_real,
                open_position=open_position, watched=watched, updates=updates))
            for hora, aviso in avisos:
                async with asyncio.timeout(10):
                    while watched.get("BTCUSDT", 0) < hora and not task.done():
                        await asyncio.sleep(0.01)
                updates["BTCUSDT"] = aviso
            if hasta is None:
                await asyncio.sleep(0.6)
            else:
                async with asyncio.timeout(10):
                    while watched.get("BTCUSDT", 0) < hasta and not task.done():
                        await asyncio.sleep(0.01)
            # En 3.11, wait_for puede tragarse una cancelación que coincide con el cierre del servidor: se insiste.
            while not task.done():
                task.cancel()
                await asyncio.wait([task], timeout=0.1)
            if not task.cancelled():
                task.result()  # el motor se cayó: que se vea por qué

    with _rest(monkeypatch, *rest_script, fallback=rest_fallback) as rest:
        asyncio.run(main())
    lines = [ln for ln in capsys.readouterr().out.splitlines() if ln.startswith("SIGNAL")]
    senales = [json.loads(ln.split("\t", 1)[1]) for ln in lines]
    return senales, rest.requests


def _resumen(senales):
    return [(s["action"], s["reason"], float(s["price"]), s["timestamp"]) for s in senales]


def _desde_que_minuto(peticiones) -> list[int]:
    """Inicio de cada petición de velas sin vigilar. En una máquina lenta puede haber más tras la última sesión."""
    return [int(p["startTime"]) for p in peticiones if "startTime" in p]


def test_stop_tocado_y_precio_recuperado(monkeypatch, capsys, motor):
    senales, peticiones = _correr(monkeypatch, capsys, motor, _CORTE, _rest_del_corte(lows={4: 94}),
                                  hasta=_hora(6), open_position=_LARGO)

    assert _resumen(senales) == [("SELL", "STOP", 95.0, BASE + 4 * MINUTE)]
    visto = _hora(3)
    assert _desde_que_minuto(peticiones)[0] == visto - visto % MINUTE


def test_el_minuto_abre_bajo_el_stop(monkeypatch, capsys, motor):
    senales, _ = _correr(monkeypatch, capsys, motor, _CORTE, _rest_del_corte(opens={4: 90}, lows={4: 89}),
                         hasta=_hora(6), open_position=_LARGO)

    assert _resumen(senales) == [("SELL", "STOP", 90.0, BASE + 4 * MINUTE)]


def test_objetivo_tocado_y_precio_de_vuelta(monkeypatch, capsys, motor):
    senales, _ = _correr(monkeypatch, capsys, motor, _CORTE, _rest_del_corte(highs={4: 111}),
                         hasta=_hora(6), open_position=_LARGO)

    assert senales == []


def test_en_real_no_se_mira_atras(monkeypatch, capsys, motor):
    senales, _ = _correr(monkeypatch, capsys, motor, _CORTE, _rest_del_corte(lows={4: 94}),
                         hasta=_hora(6), open_position=_LARGO, is_real=True)

    assert senales == []


def test_corto_con_stop_por_encima(monkeypatch, capsys, motor):
    senales, _ = _correr(monkeypatch, capsys, motor, _CORTE, _rest_del_corte(highs={4: 106}),
                         hasta=_hora(6), open_position=_CORTO)

    assert _resumen(senales) == [("COVER", "STOP", 105.0, BASE + 4 * MINUTE)]


def test_cierre_perdido_y_sigue_valiendo(monkeypatch, capsys, motor):
    senales, _ = _correr(monkeypatch, capsys, motor, _CORTE, _rest_del_corte(), _Senal(compra_desde=100),
                         hasta=_hora(6))

    assert _resumen(senales) == [("BUY", "SIGNAL", 100.0, BASE + 6 * MINUTE)]


def test_cierre_perdido_y_ya_no_vale(monkeypatch, capsys, motor):
    estrategia = _Senal()

    senales, _ = _correr(monkeypatch, capsys, motor, _CORTE, _rest_del_corte(), estrategia, hasta=_hora(6))

    assert senales == []


def test_la_vela_valorada_al_volver_se_evalua_otra_vez_a_su_cierre(monkeypatch, capsys, motor):
    sesiones = [_CORTE[0], [Send(tick(6, closed=False)), Send(tick(6, price=101))]]

    senales, _ = _correr(monkeypatch, capsys, motor, sesiones, _rest_del_corte(), _Senal(compra_desde=101),
                         hasta=_hora(6, closed=True))

    assert _resumen(senales) == [("BUY", "SIGNAL", 101.0, BASE + 6 * MINUTE)]


def test_corte_sin_cierre_perdido(monkeypatch, capsys, motor):
    sesiones = [_CORTE[0], [Send(tick(3, closed=False)), Send(tick(3, price=101))]]
    rest = [Reply(body=klines(0, 3)), Reply(body=klines(0, 3)), Reply(body=klines(3, 1))]

    senales, _ = _correr(monkeypatch, capsys, motor, sesiones, rest, _Senal(compra_desde=100),
                         hasta=_hora(3, closed=True))

    assert _resumen(senales) == [("BUY", "SIGNAL", 101.0, BASE + 3 * MINUTE)]  # al cierre, no al volver


def test_arranque_con_hora_guardada(monkeypatch, capsys, motor):
    rest = [Reply(body=klines(0, 6)), Reply(body=klines(3, 4, lows={4: 94}))]

    senales, _ = _correr(monkeypatch, capsys, motor, [_CORTE[1]], rest, _Senal(compra_desde=100),
                         hasta=_hora(6), open_position=_LARGO, watched={"BTCUSDT": _hora(3)})

    # sale por el stop del minuto 4 y, como cerraron velas sin verlas, vuelve a valorar en la 6
    assert _resumen(senales) == [("SELL", "STOP", 95.0, BASE + 4 * MINUTE),
                                 ("BUY", "SIGNAL", 100.0, BASE + 6 * MINUTE)]


def test_sin_hora_guardada(monkeypatch, capsys, motor):
    senales, peticiones = _correr(monkeypatch, capsys, motor, [_CORTE[1]], [Reply(body=klines(0, 6, lows={4: 94}))],
                                  _Senal(compra_desde=100), hasta=_hora(6), open_position=_LARGO)

    assert senales == []
    assert all(desde >= BASE + 6 * MINUTE for desde in _desde_que_minuto(peticiones))  # nada anterior al arranque


def test_con_dos_cortes_y_el_rest_caido_en_el_primero_se_revisa_todo_lo_pendiente(monkeypatch, capsys, motor):
    sesiones = [_CORTE[0], [Send(tick(5, closed=False)), Drop()], [Send(tick(7, closed=False))]]
    rest = [Reply(body=klines(0, 3)), *[Reply(503, "")] * shared_utils.KLINES_ATTEMPTS,
            Reply(body=klines(0, 7)), Reply(body=klines(3, 5, lows={4: 94}))]

    senales, peticiones = _correr(monkeypatch, capsys, motor, sesiones, rest, hasta=_hora(7), open_position=_LARGO)

    assert _resumen(senales) == [("SELL", "STOP", 95.0, BASE + 4 * MINUTE)]
    visto = _hora(3)
    assert _desde_que_minuto(peticiones)[0] == visto - visto % MINUTE  # desde el primer corte, no desde el segundo


def test_no_se_recompra_en_la_vela_a_medias_en_la_que_salto_el_stop(monkeypatch, capsys, motor):
    sesiones = [_CORTE[0], [Send(tick(6, closed=False)), Send(tick(6)), Send(tick(7))]]

    senales, _ = _correr(monkeypatch, capsys, motor, sesiones, _rest_del_corte(lows={6: 94}),
                         _Senal(compra_desde=100), hasta=_hora(7, closed=True), open_position=_LARGO)

    assert _resumen(senales) == [("SELL", "STOP", 95.0, BASE + 6 * MINUTE),
                                 ("BUY", "SIGNAL", 100.0, BASE + 7 * MINUTE)]


def test_un_primer_sembrado_fallido_en_12h_se_recupera_sin_cambiar_de_vela(monkeypatch, capsys, motor):
    monkeypatch.setattr(rt_stream, "CATCH_UP_RETRY_SECONDS", 0.2)
    monkeypatch.setattr(rt_stream, "STALE_AFTER_SECONDS", 5.0)
    mensaje = Send(tick(3, closed=False, step=H12))
    rest = [*[Reply(503, "")] * shared_utils.KLINES_ATTEMPTS, Reply(body=klines(0, 3, step=H12)),
            Reply(body=klines(0, 1))]

    senales, _ = _correr(monkeypatch, capsys, motor, [[mensaje, Wait(0.5), mensaje]], rest,
                         _Senal(compra_desde=100), hasta=_hora(3, step=H12),
                         watched={"BTCUSDT": _hora(2, step=H12)}, timeframe="12h")

    assert _resumen(senales) == [("BUY", "SIGNAL", 100.0, BASE + 3 * H12)]


def test_si_binance_aun_no_ha_publicado_la_ultima_vela_cerrada_se_reintenta(monkeypatch, capsys, motor):
    monkeypatch.setattr(rt_stream, "CATCH_UP_RETRY_SECONDS", 0.2)
    monkeypatch.setattr(rt_stream, "STALE_AFTER_SECONDS", 5.0)
    sesiones = [[Send(tick(6, closed=False)), Wait(0.5), Send(tick(6, closed=False, price=101))]]
    rest = [Reply(body=klines(0, 5)), Reply(body=klines(0, 6)), Reply(body=klines(3, 4))]

    senales, _ = _correr(monkeypatch, capsys, motor, sesiones, rest, _Senal(compra_desde=100),
                         hasta=_hora(6), watched={"BTCUSDT": _hora(3)})

    assert _resumen(senales) == [("BUY", "SIGNAL", 101.0, BASE + 6 * MINUTE)]  # no con el primer mensaje


@pytest.mark.parametrize(("is_real", "precio", "esperado"), [
    (False, 90.0, [("SELL", "STOP", 90.0)]),  # el stop no espera
    (False, 112.0, []),  # el objetivo sí: antes pudo saltar el stop
    (True, 112.0, [("SELL", "TARGET", 110.0)]),  # en real lo del stop lo dice el exchange
])
def test_sin_ponerse_al_dia_solo_se_sale_por_lo_que_no_depende_del_pasado(
        monkeypatch, capsys, motor, is_real, precio, esperado):
    visto = {"BTCUSDT": _hora(3)}
    sesiones = [[Send(tick(6, closed=False, price=precio))]]

    senales, _ = _correr(monkeypatch, capsys, motor, sesiones, [Reply(body=klines(0, 6))], _Senal(compra_desde=1),
                         open_position=_LARGO, is_real=is_real, watched=visto, rest_fallback=Reply(503, ""))

    assert [r[:3] for r in _resumen(senales)] == esperado
    assert visto == {"BTCUSDT": _hora(3)}  # sin ponerse al día no avanza


def test_el_objetivo_que_sigue_alcanzado_sale_al_ponerse_al_dia(monkeypatch, capsys, motor):
    monkeypatch.setattr(rt_stream, "CATCH_UP_RETRY_SECONDS", 0.2)
    monkeypatch.setattr(rt_stream, "STALE_AFTER_SECONDS", 5.0)
    mensaje = Send(tick(6, closed=False, price=112.0))
    rest = [Reply(body=klines(0, 6)), *[Reply(503, "")] * shared_utils.KLINES_ATTEMPTS,
            Reply(body=klines(0, 6)), Reply(body=klines(3, 4))]

    senales, peticiones = _correr(monkeypatch, capsys, motor, [[mensaje, Wait(0.5), mensaje]], rest,
                                  hasta=_hora(6), open_position=_LARGO, watched={"BTCUSDT": _hora(3)})

    assert [r[:3] for r in _resumen(senales)] == [("SELL", "TARGET", 110.0)]
    assert "startTime" in peticiones[5]  # sembrado, minutos fallidos (3), sembrado y minutos


def test_un_hueco_en_el_historico_no_impide_revisar_el_stop(monkeypatch, capsys, motor):
    # a Binance le falta la vela 1: reintentar no la va a traer, pero el sembrado llega a la última cerrada
    rest = [Reply(body=klines(0, 1) + klines(2, 4)), Reply(body=klines(3, 4, lows={4: 94}))]
    estrategia = _Senal(compra_desde=100)

    senales, _ = _correr(monkeypatch, capsys, motor, [_CORTE[1]], rest, estrategia, hasta=_hora(6),
                         open_position=_LARGO, watched={"BTCUSDT": _hora(3)})

    # y se opera con lo que tiene Binance: como cerraron velas sin verlas, valora en la 6 y recompra
    assert _resumen(senales) == [("SELL", "STOP", 95.0, BASE + 4 * MINUTE),
                                 ("BUY", "SIGNAL", 100.0, BASE + 6 * MINUTE)]


def test_las_velas_de_un_minuto_se_piden_por_paginas_e_incluyen_la_que_esta_en_curso(monkeypatch):
    ultima_pagina = klines(1000, 3)
    ultima_pagina[-1][6] = 10**15  # aún sin cerrar
    with _rest(monkeypatch, Reply(body=klines(0, 1000)), Reply(body=ultima_pagina)) as rest:
        velas = shared_utils.fetch_klines_since("BTC/USDT", BASE + 1000)

    assert [v["timestamp"] for v in velas] == [BASE + i * MINUTE for i in range(1003)]
    desde = BASE + 1000
    assert [r["startTime"] for r in rest.requests] == [str(desde - desde % MINUTE), str(BASE + 999 * MINUTE + 1)]


# ─────────────────── Velas saltadas dentro de una conexión (#185) ───────────────────

class _ConCalentamiento(_Senal):
    """Solo se evalúa con `velas` en el buffer."""

    def __init__(self, velas: int, compra_desde: float) -> None:
        super().__init__(compra_desde)
        self.WARMUP_PERIOD = velas


def test_si_el_stream_se_salta_una_vela_se_resiembra_y_se_evalua_con_todas(monkeypatch, capsys, motor):
    sesiones = [[Send(tick(3)), Send(tick(5, price=101))]]
    rest = [Reply(body=klines(0, 3)), Reply(body=klines(0, 5)), Reply(body=klines(4, 2))]

    senales, _ = _correr(monkeypatch, capsys, motor, sesiones, rest, _ConCalentamiento(6, 101),
                         hasta=_hora(5, closed=True))

    assert _resumen(senales) == [("BUY", "SIGNAL", 101.0, BASE + 5 * MINUTE)]


def test_el_stop_tocado_en_la_vela_saltada_cierra_la_posicion(monkeypatch, capsys, motor):
    sesiones = [[Send(tick(3)), Send(tick(5))]]
    rest = [Reply(body=klines(0, 3)), Reply(body=klines(0, 5)), Reply(body=klines(4, 2, lows={4: 94}))]

    senales, _ = _correr(monkeypatch, capsys, motor, sesiones, rest, hasta=_hora(5, closed=True),
                         open_position=_LARGO)

    assert _resumen(senales) == [("SELL", "STOP", 95.0, BASE + 4 * MINUTE)]


def test_si_el_rest_tampoco_tiene_la_vela_saltada_se_evalua_en_el_siguiente_cierre(monkeypatch, capsys, motor):
    monkeypatch.setattr(rt_stream, "CATCH_UP_RETRY_SECONDS", 0.2)
    monkeypatch.setattr(rt_stream, "STALE_AFTER_SECONDS", 5.0)
    sesiones = [[Send(tick(3)), Send(tick(5, price=101)), Wait(0.5), Send(tick(6, price=102))]]
    rest = [Reply(body=klines(0, 3)), Reply(body=klines(0, 4)), Reply(body=klines(0, 4) + klines(5, 1)),
            Reply(body=klines(5, 2))]

    senales, _ = _correr(monkeypatch, capsys, motor, sesiones, rest, _Senal(compra_desde=101),
                         hasta=_hora(6, closed=True))

    assert _resumen(senales) == [("BUY", "SIGNAL", 102.0, BASE + 6 * MINUTE)]


def test_si_el_rest_falla_tras_saltarse_una_vela_no_se_evalua_hasta_que_responda(monkeypatch, capsys, motor):
    monkeypatch.setattr(rt_stream, "CATCH_UP_RETRY_SECONDS", 0.2)
    monkeypatch.setattr(rt_stream, "STALE_AFTER_SECONDS", 5.0)
    sesiones = [[Send(tick(3)), Send(tick(5, price=101)), Wait(0.5), Send(tick(6, price=102))]]
    rest = [Reply(body=klines(0, 3)), *[Reply(503, "")] * shared_utils.KLINES_ATTEMPTS,
            Reply(body=klines(0, 6)), Reply(body=klines(4, 3))]

    senales, _ = _correr(monkeypatch, capsys, motor, sesiones, rest, _Senal(compra_desde=101),
                         hasta=_hora(6, closed=True))

    assert _resumen(senales) == [("BUY", "SIGNAL", 102.0, BASE + 6 * MINUTE)]


# ─────────────────── El buffer cubre el calentamiento de la estrategia (#185) ───────────────────

class _Lenta(BaseStrategy):
    populate_indicators = should_buy = should_sell = get_stop_loss = get_take_profit = lambda self, *a: None  # type: ignore


class _WarmupLargo(_Lenta):
    WARMUP_PERIOD = 600
    EMA_PERIOD = 50


class _SoloPeriodo(_Lenta):
    EMA_PERIOD = 400


@pytest.mark.parametrize(("estrategia", "velas"), [(_WarmupLargo, 600), (_SoloPeriodo, 400)])
def test_los_dos_motores_siembran_el_calentamiento_entero(monkeypatch, capsys, motor, estrategia, velas):
    pedidas: list[int] = []
    modulo, _ = motor
    monkeypatch.setattr(modulo, "fetch_recent_klines", lambda symbol, tf, limit: pedidas.append(limit) or [])

    _correr(monkeypatch, capsys, motor, [[Send(tick(3))]], [], estrategia(), hasta=_hora(3, closed=True))

    # el de IA pide además un margen
    assert pedidas[0] == velas + (engine_ai_rt.BACKFILL_MARGIN if modulo is engine_ai_rt else 0)


# ─────────────────── El cierre de una vela que no llega (#185) ───────────────────

def _evaluaciones(monkeypatch, motor, estrategia: _Senal) -> list[list[dict]]:
    """Apunta el buffer con el que se evalúa cada vez, en cualquiera de los dos motores."""
    buffers: list[list[dict]] = []
    if motor[0] is engine_ai_rt:
        monkeypatch.setattr(engine_ai_rt, "_decide_action", lambda df_buffer, *_: buffers.append(list(df_buffer)))
    else:
        def apunta(df):
            buffers.append(df.to_dict("records"))
            return df

        monkeypatch.setattr(estrategia, "populate_indicators", apunta)
    return buffers


def test_si_el_cierre_de_una_vela_llega_roto_se_resiembra_y_se_evalua_una_vez(monkeypatch, capsys, motor):
    estrategia = _Senal()
    buffers = _evaluaciones(monkeypatch, motor, estrategia)
    cierre_roto = tick(4)[:-10]
    sesiones = [[Send(tick(3)), Send(tick(4, closed=False, price=99)), Send(cierre_roto),
                 Send(tick(5, closed=False, price=101))]]
    rest = [Reply(body=klines(0, 3)), Reply(body=klines(0, 5)), Reply(body=klines(4, 2))]

    _correr(monkeypatch, capsys, motor, sesiones, rest, estrategia, hasta=_hora(5))

    assert len(buffers) == 2  # la 3 a su cierre y, por la 4, una al llegar la 5
    cierres = {c["timestamp"]: c["close"] for c in buffers[1]}
    assert cierres[BASE + 4 * MINUTE] == 100.0  # el final, no el 99 del último mensaje que se vio
    assert _sin_huecos(buffers[1])


def test_con_el_cierre_recibido_la_vela_siguiente_no_pide_nada_al_rest(monkeypatch, capsys, motor):
    sesiones = [[Send(tick(3)), Send(tick(4, closed=False)), Send(tick(4)), Send(tick(5, closed=False))]]

    _, peticiones = _correr(monkeypatch, capsys, motor, sesiones, [Reply(body=klines(0, 3))], hasta=_hora(5))

    assert len(peticiones) == 1  # solo el sembrado al conectar


# ───────────────────────────── Avisos de Java (#187) ─────────────────────────────

def _aviso(position=None, stopped_at=None) -> dict:
    return {"symbol": "BTCUSDT", "position": position, "stopped_at": stopped_at}


def _correr_con_avisos(monkeypatch, capsys, motor, mensajes, hasta, avisos=(), updates=None, open_position=None):
    """Tres velas sembradas, la estrategia da compra siempre y en los Wait se cuelan los avisos."""
    senales, _ = _correr(monkeypatch, capsys, motor, [mensajes], [Reply(body=klines(0, 3))],
                         _Senal(compra_desde=100), hasta=hasta, avisos=avisos, updates=updates,
                         open_position=open_position)
    return _resumen(senales)


def test_tras_una_compra_rechazada_se_vuelve_a_comprar_en_la_vela_siguiente(monkeypatch, capsys, motor):
    mensajes = [Send(tick(3)), Wait(0.2), Send(tick(4))]

    senales = _correr_con_avisos(monkeypatch, capsys, motor, mensajes, _hora(4, closed=True),
                                 avisos=[(_hora(3, closed=True), _aviso())])

    assert senales == [("BUY", "SIGNAL", 100.0, BASE + 3 * MINUTE), ("BUY", "SIGNAL", 100.0, BASE + 4 * MINUTE)]


def test_un_stop_en_el_exchange_no_deja_comprar_hasta_la_vela_siguiente(monkeypatch, capsys, motor):
    mensajes = [Send(tick(3)), Send(tick(4, closed=False)), Wait(0.2), Send(tick(4)), Send(tick(5))]

    senales = _correr_con_avisos(monkeypatch, capsys, motor, mensajes, _hora(5, closed=True),
                                 avisos=[(_hora(4), _aviso(stopped_at=BASE + 4 * MINUTE + 500))])

    assert senales == [("BUY", "SIGNAL", 100.0, BASE + 3 * MINUTE), ("BUY", "SIGNAL", 100.0, BASE + 5 * MINUTE)]


def test_el_aviso_inicial_de_un_stop_en_la_vela_en_curso_no_deja_comprar_en_ella(monkeypatch, capsys, motor):
    updates = {"BTCUSDT": _aviso(stopped_at=BASE + 3 * MINUTE + 500)}

    senales = _correr_con_avisos(monkeypatch, capsys, motor, [Send(tick(3)), Send(tick(4))],
                                 _hora(4, closed=True), updates=updates)

    assert senales == [("BUY", "SIGNAL", 100.0, BASE + 4 * MINUTE)]


def test_un_stop_de_hace_muchas_velas_no_impide_comprar(monkeypatch, capsys, motor):
    updates = {"BTCUSDT": _aviso(stopped_at=BASE - 100 * MINUTE)}

    senales = _correr_con_avisos(monkeypatch, capsys, motor, [Send(tick(3))], _hora(3, closed=True),
                                 updates=updates)

    assert senales == [("BUY", "SIGNAL", 100.0, BASE + 3 * MINUTE)]


def test_un_aviso_atrasado_tras_vender_no_deja_la_posicion_abierta(monkeypatch, capsys, motor):
    mensajes = [Send(tick(3, price=90)), Wait(0.2), Send(tick(4)), Wait(0.2), Send(tick(5))]
    atrasado = (_hora(3, closed=True), _aviso(position=_LARGO))  # escrito antes de que Java viera el SELL
    ultimo = (_hora(4, closed=True), _aviso(stopped_at=BASE + 3 * MINUTE + 500))

    senales = _correr_con_avisos(monkeypatch, capsys, motor, mensajes, _hora(5, closed=True),
                                 avisos=[atrasado, ultimo], open_position=_LARGO)

    assert senales == [("SELL", "STOP", 90.0, BASE + 3 * MINUTE), ("BUY", "SIGNAL", 100.0, BASE + 5 * MINUTE)]
