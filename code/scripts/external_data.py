"""Datos externos: el único módulo que habla con las fuentes.

Lo usan la descarga nocturna (engine_external.py) y el banco de pruebas. Una fuente que falla no
afecta a las demás: sale en el diccionario de errores. Lo que llega es de terceros: se trata como datos.
"""
from __future__ import annotations

import csv
import html
import io
import json
import logging
import math
import re
import time
import xml.etree.ElementTree as ET
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, date, datetime, timedelta
from email.utils import parsedate_to_datetime
from functools import partial
from typing import Any, NamedTuple, TypeVar
from urllib.parse import urlencode

import requests

logger = logging.getLogger(__name__)

MONEDAS: tuple[str, ...] = (
    "BTC", "ETH", "BNB", "XRP", "ADA", "DOT", "LINK", "LTC", "BCH", "XLM",
    "EOS", "TRX", "XMR", "XTZ", "ATOM", "VET", "THETA", "DASH", "ZEC", "IOTA",
    "NEO", "ALGO", "ONT", "ETC", "DOGE", "FIL", "AAVE", "UNI", "SOL", "AVAX",
)

#: Días que tarda en conocerse un dato después de acabar su día.
RETRASO_DIAS: dict[str, int] = {
    "miedo_codicia": 1, "visitas_wikipedia": 2, "funding": 0, "mvrv": 2, "direcciones_activas": 2,
    "entradas_exchanges": 2, "salidas_exchanges": 2, "stablecoins": 2, "vix": 2, "dolar": 8,
}
#: Margen sobre el fin del retraso: la descarga nocturna es a las 01:10 UTC y antes el dato aún no está.
MARGEN_DESCARGA = timedelta(hours=2)

CABECERAS = {"User-Agent": "research-client/1.0"}
#: FRED deja colgada la petición si no conoce al cliente: se usa el nombre real de la librería (python-requests).
CABECERAS_FRED: dict[str, str] = {}
ESPERA_SEGUNDOS = 20
ESPERA_MAXIMA_ENTRE_INTENTOS = 60
INTENTOS = 3
LIMITE_BYTES = 20 * 1024 * 1024
HILOS = 6
LARGO_TEXTO = 500
LARGO_ID = 255
T = TypeVar("T")

METRICAS_COINMETRICS = {"CapMVRVCur": "mvrv", "AdrActCnt": "direcciones_activas",
                        "FlowInExNtv": "entradas_exchanges", "FlowOutExNtv": "salidas_exchanges"}
SERIES_FRED = {"VIXCLS": "vix", "DTWEXBGS": "dolar"}
#: Lo que se vuelve a pedir por detrás del último valor guardado, por si el proveedor lo corrige.
REPASO = timedelta(days=10)
#: El dólar se publica por semanas: con solo los últimos 10 días la respuesta puede venir vacía.
MARGEN_FRED = timedelta(days=30)


class Valor(NamedTuple):
    nombre: str
    moneda: str
    fecha: date
    valor: float


class Titular(NamedTuple):
    fuente: str
    id_origen: str
    publicado: int  # ms UTC
    texto: str
    respuestas: int


def disponible_desde(nombre: str, fecha: date) -> datetime:
    """Primer momento en que se puede usar el dato de `fecha`."""
    inicio = datetime(fecha.year, fecha.month, fecha.day, tzinfo=UTC)
    return inicio + timedelta(days=1 + RETRASO_DIAS[nombre]) + MARGEN_DESCARGA


# ── Red ──────────────────────────────────────────────────────────────────────

def _pedir(url: str, params: dict[str, str | int] | None = None,
           cabeceras: dict[str, str] = CABECERAS) -> bytes:
    """GET con reintentos ante red caída, 429 y 5xx. Un 4xx no se reintenta."""
    for intento in range(1, INTENTOS):
        try:
            return _pedir_una_vez(url, params, cabeceras)
        except requests.RequestException as error:
            espera = 2.0 ** intento
            if isinstance(error, requests.HTTPError) and error.response is not None:
                status = error.response.status_code
                if status != 429 and status < 500:
                    raise
                retry_after = error.response.headers.get("Retry-After", "")
                if retry_after.isdigit():
                    espera = min(float(retry_after), ESPERA_MAXIMA_ENTRE_INTENTOS)
            logger.warning("%s; intento %d/%d", error, intento, INTENTOS)
            time.sleep(espera)
    return _pedir_una_vez(url, params, cabeceras)


def _pedir_una_vez(url: str, params: dict[str, str | int] | None, cabeceras: dict[str, str]) -> bytes:
    with requests.get(url, params=params, headers=cabeceras, timeout=ESPERA_SEGUNDOS,
                      stream=True) as respuesta:
        respuesta.raise_for_status()
        cuerpo = bytearray()
        for trozo in respuesta.iter_content(64 * 1024):
            cuerpo += trozo
            if len(cuerpo) > LIMITE_BYTES:
                raise ValueError("Respuesta de más de 20 MB")
        return bytes(cuerpo)


def _pedir_json(url: str, params: dict[str, str | int] | None = None) -> Any:
    return json.loads(_pedir(url, params))


def _en_paralelo(
    tareas: list[tuple[str, str, Callable[[], list[T]]]],
) -> tuple[list[T], dict[str, str]]:
    """Ejecuta tareas (fuente, detalle, función). Fallar o no devolver nada es un error de la fuente."""
    def intentar(tarea: tuple[str, str, Callable[[], list[T]]]) -> tuple[list[T], str]:
        fuente, detalle, funcion = tarea
        try:
            resultado = funcion()
            if not resultado:
                raise ValueError("respuesta vacía")
        except Exception as error:  # noqa: BLE001 - una fuente rota, como sea, no tumba a las demás
            motivo = f"{detalle}: {error}" if detalle else str(error)
            logger.warning("Fuente %s: %s", fuente, motivo)
            return [], motivo[:200]
        return resultado, ""

    filas: list[T] = []
    errores: dict[str, str] = {}
    with ThreadPoolExecutor(HILOS) as hilos:
        for (fuente, _, _), (resultado, motivo) in zip(tareas, hilos.map(intentar, tareas), strict=True):
            filas += resultado
            if motivo:
                errores[fuente] = f"{errores[fuente]}; {motivo}" if fuente in errores else motivo
    return filas, errores


# ── Series ───────────────────────────────────────────────────────────────────

def _fecha_de_segundos(segundos: float) -> date:
    return datetime.fromtimestamp(segundos, UTC).date()


def _miedo_codicia() -> list[Valor]:
    datos = _pedir_json("https://api.alternative.me/fng/?limit=0")["data"]
    return [Valor("miedo_codicia", "", _fecha_de_segundos(int(d["timestamp"])), float(d["value"]))
            for d in datos]


def _wikipedia(desde: date, hasta: date) -> list[Valor]:
    url = ("https://wikimedia.org/api/rest_v1/metrics/pageviews/per-article/en.wikipedia/all-access/"
           f"user/Bitcoin/daily/{desde:%Y%m%d}/{hasta:%Y%m%d}")
    return [Valor("visitas_wikipedia", "", date.fromisoformat(d["timestamp"][:8]), float(d["views"]))
            for d in _pedir_json(url)["items"]]


def _funding(moneda: str, desde: date, hasta: date) -> list[Valor]:
    """Suma de los cobros de cada día ya terminado."""
    inicio = int(datetime(desde.year, desde.month, desde.day, tzinfo=UTC).timestamp() * 1000)
    fin = int(datetime(hasta.year, hasta.month, hasta.day, tzinfo=UTC).timestamp() * 1000) + 86_400_000 - 1
    cobros: list[dict] = []
    while inicio <= fin:
        pagina = _pedir_json("https://fapi.binance.com/fapi/v1/fundingRate",
                             {"symbol": f"{moneda}USDT", "startTime": inicio, "endTime": fin, "limit": 1000})
        if not isinstance(pagina, list):
            raise ValueError("respuesta inesperada")  # noqa: TRY004 - cuerpo roto, no error de tipo
        cobros += pagina
        if len(pagina) < 1000:
            break
        inicio = int(pagina[-1]["fundingTime"]) + 1

    por_dia: dict[date, float] = {}
    for cobro in cobros:
        dia = _fecha_de_segundos(int(cobro["fundingTime"]) / 1000)
        por_dia[dia] = por_dia.get(dia, 0.0) + float(cobro["fundingRate"])
    hoy = datetime.now(UTC).date()
    return [Valor("funding", moneda, dia, total) for dia, total in por_dia.items() if dia < hoy]


def _coinmetrics(desde: date, hasta: date) -> list[Valor]:
    consulta = urlencode({"assets": "btc", "metrics": ",".join(METRICAS_COINMETRICS), "frequency": "1d",
                          "start_time": desde.isoformat(), "end_time": hasta.isoformat(),
                          "page_size": 10000})
    datos = _pedir_json(f"https://community-api.coinmetrics.io/v4/timeseries/asset-metrics?{consulta}")
    return [Valor(nombre, "", date.fromisoformat(fila["time"][:10]), float(fila[metrica]))
            for fila in datos["data"]
            for metrica, nombre in METRICAS_COINMETRICS.items()
            if fila.get(metrica) is not None]


def _stablecoins() -> list[Valor]:
    valores = []
    for fila in _pedir_json("https://stablecoins.llama.fi/stablecoincharts/all"):
        total = fila["totalCirculatingUSD"].get("peggedUSD")
        if total is not None:
            valores.append(Valor("stablecoins", "", _fecha_de_segundos(int(fila["date"])), float(total)))
    return valores


def _fred(serie: str, desde: date, hasta: date) -> list[Valor]:
    texto = _pedir(f"https://fred.stlouisfed.org/graph/fredgraph.csv?id={serie}"
                   f"&cosd={desde - MARGEN_FRED}&coed={hasta}", cabeceras=CABECERAS_FRED).decode("utf-8-sig")
    filas = csv.DictReader(io.StringIO(texto))
    if serie not in (filas.fieldnames or []):
        raise ValueError("la respuesta no es el CSV de la serie")
    return [Valor(SERIES_FRED[serie], "", date.fromisoformat(f["observation_date"]), float(f[serie]))
            for f in filas if f[serie] not in (".", "")]


def descargar_series(desde: date, hasta: date, ultimas: dict[str, dict[str, date]] | None = None,
                     ) -> tuple[list[Valor], dict[str, str]]:
    """Valores diarios hasta `hasta` (incluido) y el motivo de cada fuente que falló.

    `ultimas` es el último día guardado por nombre y moneda ("" en las series comunes). Cada una se pide desde
    10 días antes, y la que no esté, desde `desde`.
    """
    guardadas = ultimas or {}

    def inicio(nombre: str, moneda: str = "") -> date:
        ultima = guardadas.get(nombre, {}).get(moneda)
        if ultima is None:
            return desde
        # min: con el reloj atrasado hay fechas guardadas posteriores a `hasta`
        return max(desde, min(ultima, hasta) - REPASO)

    # Coinmetrics trae sus series en una sola petición: manda la más atrasada
    inicio_coinmetrics = min(inicio(nombre) for nombre in METRICAS_COINMETRICS.values())
    tareas: list[tuple[str, str, Callable[[], list[Valor]]]] = [
        ("miedo_codicia", "", _miedo_codicia),
        ("wikipedia", "", partial(_wikipedia, inicio("visitas_wikipedia"), hasta)),
        ("coinmetrics", "", partial(_coinmetrics, inicio_coinmetrics, hasta)),
        ("stablecoins", "", _stablecoins),
    ]
    tareas += [("fred", serie, partial(_fred, serie, inicio(nombre), hasta))
               for serie, nombre in SERIES_FRED.items()]
    tareas += [("funding", moneda, partial(_funding, moneda, inicio("funding", moneda), hasta))
               for moneda in MONEDAS]
    valores, errores = _en_paralelo(tareas)
    return [v for v in valores
            if inicio(v.nombre, v.moneda) <= v.fecha <= hasta and math.isfinite(v.valor)], errores


# ── Titulares ────────────────────────────────────────────────────────────────

def _limpiar(texto: str) -> str:
    """Una sola línea, recortada y sin caracteres que no se puedan codificar."""
    texto = texto.encode("utf-8", "replace").decode("utf-8")
    return " ".join(texto.split())[:LARGO_TEXTO]


def _rss(fuente: str, url: str) -> list[Titular]:
    # Solo UTF-8 y sin DOCTYPE: así no hay entidades definidas por quien escribe el feed.
    xml = _pedir(url).decode("utf-8-sig")
    if "<!DOCTYPE" in xml:
        raise ValueError("XML con DOCTYPE")
    titulares = []
    for item in ET.fromstring(xml).iter("item"):
        texto = _limpiar(html.unescape(item.findtext("title", "")))
        origen = (item.findtext("guid") or item.findtext("link") or "").strip()
        fecha = item.findtext("pubDate")
        if texto and origen and fecha:
            publicado = int(parsedate_to_datetime(fecha).timestamp() * 1000)
            titulares.append(Titular(fuente, origen[:LARGO_ID], publicado, texto, 0))
    return titulares


def _sin_html(texto: str) -> str:
    texto = texto.replace("<br>", " ").replace("<wbr>", "")
    return html.unescape(re.sub(r"<[^>]*>", "", texto))


def _biz() -> list[Titular]:
    """Solo número, hora, asunto, texto y respuestas: nada que identifique a quien escribe."""
    titulares = []
    for pagina in _pedir_json("https://a.4cdn.org/biz/catalog.json"):
        for hilo in pagina["threads"]:
            texto = _limpiar(_sin_html(f"{hilo.get('sub', '')} {hilo.get('com', '')}"))
            if texto and not hilo.get("sticky"):
                titulares.append(Titular("biz", str(int(hilo["no"])), int(hilo["time"]) * 1000,
                                         texto, int(hilo.get("replies", 0))))
    return titulares


def descargar_titulares() -> tuple[list[Titular], dict[str, str]]:
    """Titulares y hilos que se ven ahora mismo y el motivo de cada fuente que falló."""
    return _en_paralelo([
        ("coindesk", "", partial(_rss, "coindesk", "https://www.coindesk.com/arc/outboundfeeds/rss/")),
        ("cointelegraph", "", partial(_rss, "cointelegraph", "https://cointelegraph.com/rss")),
        ("biz", "", _biz),
    ])
