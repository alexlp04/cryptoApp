"""test_external_data.py — Fuentes de datos externos, con respuestas falsas (nada sale a Internet)."""
from __future__ import annotations

import json
from datetime import UTC, date, datetime, timedelta
from types import SimpleNamespace

import external_data
import pytest
import requests

DESDE = date(2024, 1, 10)
HASTA = date(2024, 1, 12)
NOMBRES = {"miedo_codicia", "visitas_wikipedia", "funding", "mvrv", "direcciones_activas",
           "entradas_exchanges", "salidas_exchanges", "stablecoins", "vix", "dolar"}


def segundos(dia: str) -> int:
    return int(datetime.fromisoformat(dia).replace(tzinfo=UTC).timestamp())


def cobro(momento: str, tasa: str) -> dict:
    return {"fundingTime": segundos(momento) * 1000, "fundingRate": tasa}


def csv_fred(serie: str) -> str:
    return f"observation_date,{serie}\n2024-01-09,1\n2024-01-10,13.5\n2024-01-11,.\n2024-01-12,14.5\n"


class Respuesta:
    def __init__(self, cuerpo, status: int = 200, cabeceras: dict | None = None) -> None:
        if not isinstance(cuerpo, str | bytes):
            cuerpo = json.dumps(cuerpo)
        self.cuerpo = cuerpo.encode() if isinstance(cuerpo, str) else cuerpo
        self.status_code = status
        self.headers = cabeceras or {}

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def raise_for_status(self):
        if self.status_code >= 400:
            raise requests.HTTPError(f"HTTP {self.status_code}", response=self)

    def iter_content(self, tamano):
        for i in range(0, len(self.cuerpo), tamano):
            yield self.cuerpo[i:i + tamano]


def respuestas_buenas() -> dict:
    return {
        "alternative.me": {"data": [{"timestamp": str(segundos(f"2024-01-{d:02d}")), "value": "50"}
                                    for d in (9, 10, 11, 12, 13)]},
        "wikimedia": {"items": [{"timestamp": "2024011000", "views": 1000}]},
        "fundingRate": [cobro("2024-01-10 00:00", "0.0001"), cobro("2024-01-10 08:00", "0.0002"),
                        cobro("2024-01-10 16:00", "0.0003"), cobro("2024-01-12 00:00", "0.0005")],
        "coinmetrics": {"data": [{"time": "2024-01-10T00:00:00Z", "CapMVRVCur": "1.5", "AdrActCnt": "900",
                                  "FlowInExNtv": "10", "FlowOutExNtv": "NaN"},
                                 {"time": "2024-01-11T00:00:00Z", "CapMVRVCur": "1.6", "AdrActCnt": "901",
                                  "FlowInExNtv": "11", "FlowOutExNtv": "12"}]},
        "llama": [{"date": str(segundos("2024-01-10")), "totalCirculatingUSD": {"peggedUSD": 100.0}}],
        "VIXCLS": csv_fred("VIXCLS"),
        "DTWEXBGS": csv_fred("DTWEXBGS"),
    }


@pytest.fixture
def red(monkeypatch):
    """Sustituye requests.get: cada trozo de URL tiene su respuesta, su excepción o una función."""
    falsa = SimpleNamespace(respuestas=respuestas_buenas(), pedidas=[], esperas=[])

    def get(url, params=None, **kwargs):
        params = params or {}
        falsa.pedidas.append((url, dict(params), kwargs))
        completa = url + json.dumps(params)
        for trozo, respuesta in falsa.respuestas.items():
            if trozo in completa:
                if callable(respuesta):
                    respuesta = respuesta(params)
                if isinstance(respuesta, Exception):
                    raise respuesta
                return respuesta if isinstance(respuesta, Respuesta) else Respuesta(respuesta)
        raise AssertionError(f"URL no esperada: {completa}")

    monkeypatch.setattr(external_data.requests, "get", get)
    monkeypatch.setattr(external_data.time, "sleep", falsa.esperas.append)
    return falsa


def de(valores, nombre, moneda=None):
    return {v.fecha: v.valor for v in valores
            if v.nombre == nombre and (moneda is None or v.moneda == moneda)}


# ── Series ──────────────────────────────────────────────────────────────────

def test_se_obtienen_los_diez_nombres(red):
    valores, errores = external_data.descargar_series(DESDE, HASTA)

    assert errores == {}
    assert {v.nombre for v in valores} == NOMBRES
    assert set(external_data.RETRASO_DIAS) == NOMBRES
    assert {v.moneda for v in valores if v.nombre != "funding"} == {""}
    assert {v.moneda for v in valores if v.nombre == "funding"} == set(external_data.MONEDAS)


def test_nada_fuera_del_rango_pedido(red):
    valores, _ = external_data.descargar_series(DESDE, HASTA)

    assert all(DESDE <= v.fecha <= HASTA for v in valores)
    assert sorted(de(valores, "miedo_codicia")) == [DESDE, date(2024, 1, 11), HASTA]


def test_el_funding_de_un_dia_es_la_suma_de_sus_cobros(red):
    valores, _ = external_data.descargar_series(DESDE, HASTA)

    assert de(valores, "funding", "BTC")[DESDE] == pytest.approx(0.0006)


def test_el_funding_se_pide_por_paginas(red):
    llena = [{"fundingTime": segundos("2024-01-10") * 1000 + i, "fundingRate": "0.001"} for i in range(1000)]

    def paginas(params):
        primera = params["startTime"] == segundos("2024-01-10") * 1000
        return llena if primera else [cobro("2024-01-11 00:00", "0.5")]

    red.respuestas["fundingRate"] = paginas
    valores, errores = external_data.descargar_series(DESDE, HASTA)

    assert errores == {}
    assert de(valores, "funding", "BTC") == {DESDE: pytest.approx(1.0), date(2024, 1, 11): 0.5}


def test_el_funding_de_un_dia_sin_terminar_no_entra(red):
    hoy = datetime.now(UTC).date()
    ayer = hoy - timedelta(days=1)
    red.respuestas["fundingRate"] = [cobro(f"{ayer} 08:00", "0.1"), cobro(f"{hoy} 00:00", "0.2")]

    valores, _ = external_data.descargar_series(ayer, hoy)

    assert de(valores, "funding", "BTC") == {ayer: 0.1}


def test_un_punto_de_fred_se_salta_y_un_valor_no_finito_se_descarta(red):
    valores, _ = external_data.descargar_series(DESDE, HASTA)

    assert de(valores, "vix") == {DESDE: 13.5, HASTA: 14.5}
    assert de(valores, "salidas_exchanges") == {date(2024, 1, 11): 12.0}


def test_fred_se_pide_con_margen_porque_el_dolar_se_publica_por_semanas(red):
    red.respuestas["DTWEXBGS"] = "observation_date,DTWEXBGS\n2024-01-05,120\n"

    _, errores = external_data.descargar_series(DESDE, HASTA)

    assert errores == {}
    url = next(u for u, _, _ in red.pedidas if "DTWEXBGS" in u)
    assert "cosd=2023-12-11" in url


def test_las_peticiones_se_identifican_sin_datos_del_proyecto_y_con_espera_maxima(red):
    external_data.descargar_series(DESDE, HASTA)

    for url, _, kwargs in red.pedidas:
        # FRED solo responde al nombre que pone la propia librería
        assert kwargs["headers"] == ({} if "fred" in url else {"User-Agent": "research-client/1.0"})
        assert kwargs["timeout"] == 20


# ── Desde dónde se pide cada serie ──────────────────────────────────────────

INICIO = date(2017, 1, 1)


def ultimas_en(fecha: date) -> dict[str, dict[str, date]]:
    """Todas las series y monedas guardadas hasta `fecha`."""
    ultimas = {nombre: {"": fecha} for nombre in NOMBRES - {"funding"}}
    ultimas["funding"] = dict.fromkeys(external_data.MONEDAS, fecha)
    return ultimas


def inicios_del_funding(red) -> dict[str, date]:
    return {params["symbol"].removesuffix("USDT"): datetime.fromtimestamp(params["startTime"] / 1000, UTC).date()
            for url, params, _ in red.pedidas if "fundingRate" in url}


def url_de(red, trozo: str) -> str:
    return next(url for url, _, _ in red.pedidas if trozo in url)


def test_una_moneda_sin_historia_se_pide_entera_y_las_demas_diez_dias(red):
    ultimas = ultimas_en(HASTA)
    del ultimas["funding"]["SOL"]

    external_data.descargar_series(INICIO, HASTA, ultimas)

    inicios = inicios_del_funding(red)
    assert inicios.pop("SOL") == INICIO
    assert set(inicios.values()) == {date(2024, 1, 2)}


def test_una_moneda_atrasada_se_pide_desde_donde_se_quedo(red):
    ultimas = ultimas_en(HASTA)
    ultimas["funding"]["ETH"] = HASTA - timedelta(days=20)

    external_data.descargar_series(INICIO, HASTA, ultimas)

    assert inicios_del_funding(red)["ETH"] == HASTA - timedelta(days=30)
    assert inicios_del_funding(red)["BTC"] == date(2024, 1, 2)


def test_en_coinmetrics_manda_la_metrica_atrasada(red):
    ultimas = ultimas_en(HASTA)
    ultimas["mvrv"][""] = date(2023, 12, 20)

    external_data.descargar_series(INICIO, HASTA, ultimas)

    assert "start_time=2023-12-10" in url_de(red, "coinmetrics")


def test_si_falta_una_metrica_de_coinmetrics_se_pide_entero(red):
    ultimas = ultimas_en(HASTA)
    del ultimas["salidas_exchanges"]

    external_data.descargar_series(INICIO, HASTA, ultimas)

    assert "start_time=2017-01-01" in url_de(red, "coinmetrics")


def test_solo_entra_lo_que_toca_a_cada_serie(red):
    """Lo que la fuente manda de más (el miedo y codicia llega entero) no se devuelve."""
    ultimas = ultimas_en(HASTA)
    ultimas["miedo_codicia"][""] = date(2024, 1, 21)  # se pide desde el 11

    valores, _ = external_data.descargar_series(INICIO, date(2024, 1, 21), ultimas)

    assert sorted(de(valores, "miedo_codicia")) == [date(2024, 1, 11), date(2024, 1, 12), date(2024, 1, 13)]


def test_con_el_reloj_atrasado_se_piden_los_diez_dias_anteriores_a_hoy(red):
    valores, errores = external_data.descargar_series(INICIO, HASTA, ultimas_en(date(2024, 3, 1)))

    assert errores == {}
    assert set(inicios_del_funding(red).values()) == {date(2024, 1, 2)}
    assert max(v.fecha for v in valores) == HASTA


# ── Fallos ──────────────────────────────────────────────────────────────────

def test_una_fuente_mala_no_se_lleva_a_las_demas(red):
    red.respuestas["alternative.me"] = Respuesta("fallo", status=500)
    red.respuestas["wikimedia"] = Respuesta("<html><body>Mantenimiento</body></html>")
    red.respuestas["llama"] = []

    valores, errores = external_data.descargar_series(DESDE, HASTA)

    assert set(errores) == {"miedo_codicia", "wikipedia", "stablecoins"}
    assert {v.nombre for v in valores} == NOMBRES - {"miedo_codicia", "visitas_wikipedia", "stablecoins"}


def test_si_falla_una_moneda_del_funding_se_guardan_las_otras(red):
    buenas = red.respuestas["fundingRate"]
    red.respuestas["fundingRate"] = lambda p: [] if p["symbol"] == "XMRUSDT" else buenas

    valores, errores = external_data.descargar_series(DESDE, HASTA)

    assert list(errores) == ["funding"]
    assert errores["funding"].startswith("XMR: ")
    assert "BTC" not in errores["funding"]
    assert de(valores, "funding", "BTC")


def test_un_error_de_fred_dice_que_serie_y_guarda_la_otra(red):
    red.respuestas["VIXCLS"] = Respuesta("<html>error</html>")

    valores, errores = external_data.descargar_series(DESDE, HASTA)

    assert errores["fred"].startswith("VIXCLS: ")
    assert de(valores, "dolar")


@pytest.mark.parametrize("fallo", [requests.ConnectionError("caída"), requests.Timeout("lenta"),
                                   Respuesta("", status=429), Respuesta("", status=503)])
def test_reintenta_red_caida_429_y_5xx(red, fallo):
    buena = red.respuestas["alternative.me"]
    cola = [fallo, fallo, buena]
    red.respuestas["alternative.me"] = lambda p: cola.pop(0)

    valores, errores = external_data.descargar_series(DESDE, HASTA)

    assert errores == {}
    assert de(valores, "miedo_codicia")
    assert cola == []


def test_respeta_retry_after_y_se_rinde_al_tercer_intento(red):
    red.respuestas["alternative.me"] = Respuesta("", status=429, cabeceras={"Retry-After": "7"})

    _, errores = external_data.descargar_series(DESDE, HASTA)

    assert "429" in errores["miedo_codicia"]
    assert sum("alternative.me" in u for u, _, _ in red.pedidas) == 3
    assert red.esperas == [7.0, 7.0]


def test_un_4xx_no_se_reintenta(red):
    red.respuestas["alternative.me"] = Respuesta("", status=404)

    _, errores = external_data.descargar_series(DESDE, HASTA)

    assert "miedo_codicia" in errores
    assert sum("alternative.me" in u for u, _, _ in red.pedidas) == 1


def test_una_respuesta_de_mas_de_20_mb_se_rechaza(red):
    red.respuestas["alternative.me"] = Respuesta(b" " * (20 * 1024 * 1024 + 1))

    _, errores = external_data.descargar_series(DESDE, HASTA)

    assert "20 MB" in errores["miedo_codicia"]


@pytest.mark.parametrize(("nombre", "fecha", "desde"), [
    ("miedo_codicia", date(2024, 1, 10), datetime(2024, 1, 12, 2, tzinfo=UTC)),
    ("funding", date(2024, 1, 10), datetime(2024, 1, 11, 2, tzinfo=UTC)),
    ("dolar", date(2024, 1, 10), datetime(2024, 1, 19, 2, tzinfo=UTC)),
])
def test_disponible_desde(nombre, fecha, desde):
    assert external_data.disponible_desde(nombre, fecha) == desde


# ── Titulares ───────────────────────────────────────────────────────────────

def rss(items: str, prologo: str = "") -> str:
    return f'<?xml version="1.0" encoding="UTF-8"?>{prologo}<rss version="2.0"><channel>{items}</channel></rss>'


ITEM = ("<item><title><![CDATA[Bitcoin &#8217;sube&#8217; 🚀\n  hoy]]></title><guid>id-1</guid>"
        "<link>https://x/1</link><pubDate>Wed, 10 Jan 2024 12:00:00 +0000</pubDate></item>"
        "<item><title>A &amp; B</title><link>https://x/2</link>"
        "<pubDate>Wed, 10 Jan 2024 13:00:00 +0100</pubDate></item>"
        "<item><link>https://x/sin-titulo</link></item>")

CATALOGO = [{"page": 1, "threads": [
    {"no": 1, "sticky": 1, "time": 1704888000, "com": "fijado", "replies": 9},
    {"no": 2, "time": 1704888000, "sub": "BTC &amp; ETH", "name": "Anonymous", "trip": "!abc", "id": "Xy",
     "com": '<a href="#p1" class="quotelink">&gt;&gt;1</a><br>sube<br>mu<wbr>cho', "replies": 3,
     "filename": "foto", "ext": ".jpg"},
    {"no": 3, "time": 1704888001, "com": "x" * 10_000},
    {"no": 4, "time": 1704888002, "replies": 0},
    {"no": 5, "time": 1704888003, "com": "roto \ud800 aquí", "replies": 0},
]}]


@pytest.fixture
def foros(red):
    red.respuestas = {"coindesk": rss(ITEM), "cointelegraph": rss(ITEM), "4cdn": CATALOGO}
    return red


def test_rss_con_cdata_y_entidades(foros):
    titulares, errores = external_data.descargar_titulares()

    assert errores == {}
    coindesk = [t for t in titulares if t.fuente == "coindesk"]
    assert coindesk == [
        external_data.Titular("coindesk", "id-1", segundos("2024-01-10 12:00") * 1000,
                              "Bitcoin ’sube’ 🚀 hoy", 0),
        external_data.Titular("coindesk", "https://x/2", segundos("2024-01-10 12:00") * 1000, "A & B", 0),
    ]


def test_de_biz_solo_salen_los_campos_acordados(foros):
    titulares, _ = external_data.descargar_titulares()

    biz = [t for t in titulares if t.fuente == "biz"]
    assert biz[0] == external_data.Titular("biz", "2", 1704888000000, "BTC & ETH >>1 sube mucho", 3)
    assert [t.id_origen for t in biz] == ["2", "3", "5"]  # sin el fijado ni el que solo es imagen
    assert biz[1].texto == "x" * 500
    assert biz[1].respuestas == 0
    biz[2].texto.encode("utf-8")  # un sustituto suelto rompería el envío a Java


@pytest.mark.parametrize("cuerpo", [
    rss(ITEM, '<!DOCTYPE rss [<!ENTITY a "b">]>'),
    rss(ITEM).encode("utf-16"),
    rss(""),
    "<html><body>Error</body></html>",
])
def test_un_feed_peligroso_o_vacio_cuenta_como_fallo(foros, cuerpo):
    foros.respuestas["coindesk"] = cuerpo

    titulares, errores = external_data.descargar_titulares()

    assert list(errores) == ["coindesk"]
    assert {t.fuente for t in titulares} == {"cointelegraph", "biz"}
