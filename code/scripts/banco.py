"""banco.py — ¿gana dinero esta idea, sin engañarse?

Una idea es un fichero con una clase `Idea`: recibe un `Panel` (velas de 12h y datos externos) y devuelve, para
cada vela y moneda, qué parte del dinero tendría puesta (de 0 a 1) y, si quiere, un stop. El banco la prueba año
a año, comprueba que no mire el futuro y la compara con la ruptura y con mantener las monedas.

Uso:  python code/scripts/banco.py code/ideas/mi_idea.py [--desde 2021] [--hasta 2024] [--coste 0.0065]
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import importlib.util
import math
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, fields
from datetime import UTC, date, datetime
from pathlib import Path
from typing import Any

import numpy as np
import pandas as pd
from shared_utils import PROJECT_ROOT, _klines_page

IDEAS = Path(PROJECT_ROOT) / "code" / "ideas"
CARPETA = Path(PROJECT_ROOT) / "results" / "banco"
REGISTRO = Path(PROJECT_ROOT) / "results" / "experimentos.csv"

# 2025 en adelante ya se miró con la ruptura: el examen limpio es el paper trading.
ULTIMO_ANIO = 2024
FIN = pd.Timestamp(f"{ULTIMO_ANIO + 1}-01-01", tz="UTC")
PRIMERA_APERTURA = pd.Timestamp("2017-08-01", tz="UTC")
DURACION_VELA = pd.Timedelta("12h")
VELAS_AL_ANIO = 730
HUECO_ENTRENAMIENTO = pd.Timedelta("7D")  # para que ninguna etiqueta cruce al año de prueba
# Un dato externo deja de valer pasado este tiempo sin otro nuevo: cubre fines de semana y festivos.
CADUCIDAD_EXTERNO = pd.Timedelta("7D")
CORTES_DEL_FUTURO = 20
SORTEOS = 2000
SEMILLA = 1
EUROS = 50


class IdeaRechazada(Exception):
    """La idea cambia decisiones ya tomadas cuando conoce el futuro."""


@dataclass(frozen=True)
class Panel:
    """Todas las tablas tienen como índice el cierre de la vela (UTC) y como columnas las monedas."""

    open: pd.DataFrame
    high: pd.DataFrame
    low: pd.DataFrame
    close: pd.DataFrame
    volume: pd.DataFrame
    funding: pd.DataFrame
    externos: pd.DataFrame  # columnas = los otros datos externos

    def hasta(self, momento: pd.Timestamp) -> Panel:
        return Panel(**{f.name: getattr(self, f.name).loc[:momento] for f in fields(self)})


@dataclass(frozen=True)
class Simulacion:
    retornos: pd.Series  # por vela, sobre todo el dinero
    entradas: pd.Series  # posiciones nuevas en cada vela

    @property
    def operaciones(self) -> int:
        return int(self.entradas.sum())


@dataclass(frozen=True)
class Veredicto:
    anios_ganados: int
    anios: int
    diferencia_anual: float
    intervalo: tuple[float, float]  # 90 %
    pasa: bool


# ── Datos ────────────────────────────────────────────────────────────────────

def _guardar(tabla: pd.DataFrame, fichero: Path) -> None:
    """Se escribe aparte y se renombra: una descarga cortada no debe quedar como copia buena."""
    fichero.parent.mkdir(parents=True, exist_ok=True)
    temporal = fichero.with_name(fichero.name + ".tmp")
    tabla.to_csv(temporal, index=False, compression="gzip")
    temporal.replace(fichero)


def _bajar_velas(simbolo: str) -> pd.DataFrame:
    desde = int(PRIMERA_APERTURA.timestamp() * 1000)
    fin = int(FIN.timestamp() * 1000) - 1
    filas: list = []
    while desde <= fin:
        pagina = _klines_page({"symbol": simbolo, "interval": "12h", "startTime": desde, "endTime": fin,
                               "limit": 1000})
        filas += pagina
        if len(pagina) < 1000:
            break
        desde = int(pagina[-1][0]) + 1
    if not filas:
        raise ValueError(f"Binance no da velas de {simbolo}")
    columnas = ["t", "open", "high", "low", "close", "volume"]
    return pd.DataFrame([fila[:6] for fila in filas], columns=columnas).astype(float)


def cargar_velas(moneda: str, carpeta: Path) -> pd.DataFrame:
    """Velas de 12h contra USDT (t = apertura en ms), de la copia en disco si la hay."""
    fichero = carpeta / f"{moneda}USDT-12h.csv.gz"
    if not fichero.exists():
        _guardar(_bajar_velas(f"{moneda}USDT"), fichero)
    return pd.read_csv(fichero)


def _tablas_de_velas(monedas: tuple[str, ...], carpeta: Path) -> dict[str, pd.DataFrame]:
    with ThreadPoolExecutor(6) as hilos:
        velas = list(hilos.map(lambda moneda: cargar_velas(moneda, carpeta), monedas))
    for i, tabla in enumerate(velas):
        cierre = pd.to_datetime(tabla["t"].astype("int64"), unit="ms", utc=True) + DURACION_VELA
        velas[i] = tabla.set_index(pd.DatetimeIndex(cierre))[lambda t: t.index < FIN]
    return {campo: pd.DataFrame({m: v[campo] for m, v in zip(monedas, velas, strict=True)}).sort_index()
            for campo in ("open", "high", "low", "close", "volume")}


def _cargar_valores_externos(carpeta: Path) -> pd.DataFrame:
    """Columnas nombre, moneda, fecha, valor. Con una fuente caída no se guarda copia: se reintentará."""
    fichero = carpeta / "externos.csv.gz"
    if fichero.exists():
        return pd.read_csv(fichero, keep_default_na=False, parse_dates=["fecha"])
    import external_data

    valores, errores = external_data.descargar_series(date(2017, 1, 1), date(ULTIMO_ANIO, 12, 31))
    tabla = pd.DataFrame([(v.nombre, v.moneda, pd.Timestamp(v.fecha), v.valor) for v in valores],
                         columns=["nombre", "moneda", "fecha", "valor"])
    if errores:
        for fuente, motivo in errores.items():
            print(f"AVISO: faltan datos de {fuente}: {motivo}", file=sys.stderr)
    else:
        _guardar(tabla, fichero)
    return tabla


def _alinear(filas: pd.DataFrame, indice: pd.DatetimeIndex) -> pd.Series:
    """En cada vela, el último valor que ya se conocía a su cierre."""
    import external_data

    if filas.empty:
        return pd.Series(np.nan, index=indice)
    desde = [external_data.disponible_desde(f.nombre, f.fecha.date()) for f in filas.itertuples()]
    serie = pd.Series(filas["valor"].to_numpy(float), index=pd.to_datetime(desde, utc=True)).sort_index()
    return serie.reindex(indice, method="ffill", tolerance=CADUCIDAD_EXTERNO)


def cargar_panel(hasta: int, carpeta: Path = CARPETA) -> Panel:
    if hasta > ULTIMO_ANIO:
        raise ValueError(f"El banco no lee años posteriores a {ULTIMO_ANIO}: ya se han usado como examen")
    import external_data

    tablas = _tablas_de_velas(external_data.MONEDAS, carpeta)
    indice = tablas["close"].index
    valores = _cargar_valores_externos(carpeta)
    nombres = [n for n in external_data.RETRASO_DIAS if n != "funding"]
    externos = pd.DataFrame({n: _alinear(valores[valores["nombre"] == n], indice) for n in nombres}, index=indice)
    funding = valores[valores["nombre"] == "funding"]
    funding_por_moneda = pd.DataFrame({m: _alinear(funding[funding["moneda"] == m], indice)
                                       for m in external_data.MONEDAS}, index=indice)
    return Panel(funding=funding_por_moneda, externos=externos, **tablas)


# ── Simulación ───────────────────────────────────────────────────────────────

def _tabla_de_la_idea(tabla: pd.DataFrame, panel: Panel) -> np.ndarray:
    return tabla.reindex(index=panel.close.index, columns=panel.close.columns).to_numpy(float)


def simular(panel: Panel, posiciones: pd.DataFrame, stops: pd.DataFrame | None, coste: float) -> Simulacion:
    """El peso decidido al cierre de una vela gana o pierde en la siguiente, que es donde se anota su coste.

    El stop se fija al entrar. Si el mínimo de una vela lo toca se sale a min(stop, apertura), y esa moneda
    queda fuera hasta que su peso pedido haya sido 0 en algún cierre.

    shortcut: mantener un peso constante mientras los precios cambian no paga comisiones; si una idea vive de
    reequilibrar en cada vela, hay que cobrárselo.
    """
    apertura, minimo, cierre = (t.to_numpy(float) for t in (panel.open, panel.low, panel.close))
    pedidos = np.nan_to_num(_tabla_de_la_idea(posiciones, panel))
    if ((pedidos < 0) | (pedidos > 1)).any():
        raise ValueError("Los pesos de una idea van entre 0 y 1")
    precios_stop = np.full(cierre.shape, np.nan) if stops is None else _tabla_de_la_idea(stops, panel)

    velas, monedas = cierre.shape
    peso = np.zeros(monedas)   # lo que se tiene al empezar la vela
    antes = np.zeros(monedas)  # lo que se tenía antes de la última decisión
    stop = np.full(monedas, np.nan)
    bloqueada = np.zeros(monedas, dtype=bool)
    retornos = np.zeros(velas)
    entradas = np.zeros(velas, dtype=int)

    for i in range(velas):
        retornos[i] -= coste * np.abs(peso - antes).sum()
        entradas[i] = np.count_nonzero((antes == 0) & (peso > 0))
        for m in range(monedas):
            if peso[m] == 0 or np.isnan(cierre[i, m]):
                continue
            if minimo[i, m] <= stop[m]:
                salida = min(stop[m], apertura[i, m])
                retornos[i] += peso[m] * (salida / cierre[i - 1, m] - 1 - coste)
                peso[m] = 0
                bloqueada[m] = True
            else:
                retornos[i] += peso[m] * (cierre[i, m] / cierre[i - 1, m] - 1)

        nuevo = np.where(np.isnan(cierre[i]), 0.0, pedidos[i])
        bloqueada &= nuevo > 0
        nuevo[bloqueada] = 0
        nuevo /= max(nuevo.sum(), 1.0)
        for m in range(monedas):
            if peso[m] == 0 and nuevo[m] > 0:
                stop[m] = precios_stop[i, m]
        antes, peso = peso, nuevo

    return Simulacion(pd.Series(retornos, index=panel.close.index), pd.Series(entradas, index=panel.close.index))


# ── Ideas y recorrido por años ───────────────────────────────────────────────

def cargar_idea(fichero: Path) -> Any:
    spec = importlib.util.spec_from_file_location(f"idea_{fichero.stem}", fichero)
    if spec is None or spec.loader is None:
        raise ValueError(f"No se pudo cargar la idea: {fichero}")
    modulo = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = modulo
    spec.loader.exec_module(modulo)
    return modulo.Idea()


def _decisiones(idea: Any, panel: Panel) -> dict[str, pd.DataFrame]:
    decisiones = {"posiciones": idea.posiciones(panel)}
    if hasattr(idea, "stops"):
        decisiones["stops"] = idea.stops(panel)
    return decisiones


def _fechas_de_corte(posiciones: pd.DataFrame, cortes: int, desde: pd.Timestamp | None) -> list[pd.Timestamp]:
    """Fechas al azar, y otras tantas entre las velas en que la idea cambia de decisión: es donde se nota."""
    cambia = posiciones.fillna(0).diff().fillna(0).ne(0).any(axis=1)
    fechas = posiciones.index
    if desde is not None:
        cambia, fechas = cambia[cambia.index >= desde], fechas[fechas >= desde]
    azar = np.random.default_rng(SEMILLA)
    elegidas: set[pd.Timestamp] = set()
    for candidatas in (fechas, cambia.index[cambia]):
        elegidas.update(candidatas[azar.choice(len(candidatas), size=min(cortes, len(candidatas)), replace=False)])
    return sorted(elegidas)


def mira_el_futuro(idea: Any, panel: Panel, cortes: int = CORTES_DEL_FUTURO,
                   desde: pd.Timestamp | None = None) -> str | None:
    """Repite la idea con los datos cortados en varias fechas: lo ya decidido no puede cambiar.

    Devuelve None, o en qué se ha notado.
    """
    completas = _decisiones(idea, panel)
    for corte in _fechas_de_corte(completas["posiciones"], cortes, desde):
        cortadas = _decisiones(idea, panel.hasta(corte))
        for nombre, completa in completas.items():
            esperado = completa.loc[:corte].to_numpy(float)
            obtenido = cortadas[nombre].reindex_like(completa.loc[:corte]).to_numpy(float)
            if nombre == "posiciones":
                esperado, obtenido = np.nan_to_num(esperado), np.nan_to_num(obtenido)
            if not np.allclose(esperado, obtenido, equal_nan=True):
                return f"mira el futuro: al cortar los datos en {corte:%Y-%m-%d %H:%M} cambian sus {nombre}"
    return None


def recorrer(idea: Any, panel: Panel, anios: list[int], coste: float, vigilar: bool) -> Simulacion:
    """Prueba cada año entrenando solo con lo anterior y lo simula todo seguido."""
    cortes = math.ceil(CORTES_DEL_FUTURO / len(anios))
    trozos: dict[str, list[pd.DataFrame]] = {}
    for anio in anios:
        inicio = pd.Timestamp(f"{anio}-01-01", tz="UTC")
        visible = panel.hasta(pd.Timestamp(f"{anio}-12-31 23:59", tz="UTC"))
        if not (visible.close.index >= inicio).any():
            raise ValueError(f"No hay velas de {anio}")
        if hasattr(idea, "entrenar"):
            idea.entrenar(panel.hasta(inicio - HUECO_ENTRENAMIENTO))
        if vigilar:
            motivo = mira_el_futuro(idea, visible, cortes, desde=inicio)
            if motivo:
                raise IdeaRechazada(motivo)
        for nombre, tabla in _decisiones(idea, visible).items():
            usado = tabla[tabla.index >= inicio]
            if anio == anios[0]:  # la última decisión de antes es la que se tiene al empezar el año
                usado = pd.concat([tabla[tabla.index < inicio].tail(1), usado])
            trozos.setdefault(nombre, []).append(usado)

    decisiones = {nombre: pd.concat(partes) for nombre, partes in trozos.items()}
    fechas = decisiones["posiciones"].index
    tramo = Panel(**{f.name: getattr(panel, f.name).loc[fechas] for f in fields(panel)})
    completa = simular(tramo, decisiones["posiciones"], decisiones.get("stops"), coste)
    primera = pd.Timestamp(f"{anios[0]}-01-01", tz="UTC")
    return Simulacion(completa.retornos.loc[primera:], completa.entradas.loc[primera:])


# ── Medidas y veredicto ──────────────────────────────────────────────────────

def _ganancia(retornos: pd.Series) -> float:
    return float((1 + retornos).prod() - 1)


def _medidas(retornos: pd.Series) -> tuple[float, float, float]:
    """(ganancia anual, Sharpe, peor caída)."""
    capital = (1 + retornos).cumprod()
    anual = capital.iloc[-1] ** (VELAS_AL_ANIO / len(retornos)) - 1
    desviacion = retornos.std()
    sharpe = retornos.mean() / desviacion * VELAS_AL_ANIO ** 0.5 if desviacion > 0 else 0.0
    caida = (capital / capital.cummax().clip(lower=1) - 1).min()
    return float(anual), float(sharpe), float(caida)


def _intervalo_por_meses(diferencia: pd.Series) -> tuple[float, float]:
    """Intervalo del 90 % de la diferencia anual, sorteando meses enteros con repetición."""
    meses = diferencia.groupby([diferencia.index.year, diferencia.index.month])
    sumas, velas = meses.sum().to_numpy(), meses.count().to_numpy()
    elegidos = np.random.default_rng(SEMILLA).integers(len(sumas), size=(SORTEOS, len(sumas)))
    medias = sumas[elegidos].sum(axis=1) / velas[elegidos].sum(axis=1) * VELAS_AL_ANIO
    bajo, alto = np.percentile(medias, [5, 95])
    return float(bajo), float(alto)


def veredicto(idea: pd.Series, ruptura: pd.Series) -> Veredicto:
    """Pasa si gana a la ruptura en 3 de cada 4 años y el intervalo entero de la diferencia queda sobre 0."""
    por_anio_idea = idea.groupby(idea.index.year).apply(_ganancia)
    por_anio_ruptura = ruptura.groupby(ruptura.index.year).apply(_ganancia)
    ganados = int((por_anio_idea > por_anio_ruptura).sum())
    anios = len(por_anio_idea)
    diferencia = idea - ruptura
    intervalo = _intervalo_por_meses(diferencia)
    pasa = ganados >= math.ceil(0.75 * anios) and intervalo[0] > 0
    return Veredicto(ganados, anios, float(diferencia.mean() * VELAS_AL_ANIO), intervalo, pasa)


# ── Registro e informe ───────────────────────────────────────────────────────

def _commit() -> str:
    proceso = subprocess.run(["git", "rev-parse", "--short", "HEAD"], cwd=PROJECT_ROOT,
                             capture_output=True, text=True, check=False)
    return proceso.stdout.strip()


def registrar(idea: str, huella: str, resultado: str) -> int:
    """Añade la prueba al registro y devuelve cuántas ideas distintas (por huella) lleva."""
    nuevo = not REGISTRO.exists()
    REGISTRO.parent.mkdir(parents=True, exist_ok=True)
    with open(REGISTRO, "a", newline="", encoding="utf-8") as fichero:
        escritor = csv.writer(fichero)
        if nuevo:
            escritor.writerow(["fecha", "idea", "huella", "commit", "resultado"])
        escritor.writerow([datetime.now(UTC).isoformat(timespec="seconds"), idea, huella, _commit(), resultado])
    with open(REGISTRO, newline="", encoding="utf-8") as fichero:
        return len({fila["huella"] for fila in csv.DictReader(fichero)})


def _linea(etiqueta: str, simulacion: Simulacion, anio: int | None) -> str:
    retornos, entradas = simulacion.retornos, simulacion.entradas
    if anio is not None:
        retornos, entradas = retornos[retornos.index.year == anio], entradas[entradas.index.year == anio]
    anual, sharpe, caida = _medidas(retornos)
    return (f"  {etiqueta:10s} anual {anual:+8.1%}  Sharpe {sharpe:5.2f}  peor caída {caida:7.1%}  "
            f"operaciones {int(entradas.sum()):5d}")


def informe(simulaciones: dict[str, Simulacion], resultado: Veredicto, anios: list[int]) -> str:
    lineas: list[str] = []
    for anio in [*anios, None]:
        lineas.append("TOTAL" if anio is None else str(anio))
        lineas += [_linea(nombre, simulacion, anio) for nombre, simulacion in simulaciones.items()]
    idea = simulaciones["idea"].retornos
    euros = "  ".join(f"{anio}: {EUROS * _ganancia(idea[idea.index.year == anio]):+.2f} €" for anio in anios)
    bajo, alto = resultado.intervalo
    lineas += [
        f"Con {EUROS} € la idea ganaría  {euros}",
        (f"Diferencia anual con la ruptura {resultado.diferencia_anual:+.1%} (90 %: {bajo:+.1%} a {alto:+.1%}); "
         f"gana en {resultado.anios_ganados} de {resultado.anios} años"),
        "VEREDICTO: " + ("PASA" if resultado.pasa else "NO PASA"),
        "Las 30 monedas se eligieron sabiendo cuáles eran grandes en 2021: los resultados salen algo optimistas.",
    ]
    return "\n".join(lineas)


def _probar(fichero: Path, anios: list[int], coste: float) -> tuple[str, str]:
    """(texto del informe, resumen para el registro)."""
    panel = cargar_panel(anios[-1])
    simulaciones = {"idea": recorrer(cargar_idea(fichero), panel, anios, coste, vigilar=True)}
    for nombre in ("ruptura", "mantener"):
        referencia = cargar_idea(IDEAS / f"{nombre}.py")
        simulaciones[nombre] = recorrer(referencia, panel, anios, coste, vigilar=False)
    resultado = veredicto(simulaciones["idea"].retornos, simulaciones["ruptura"].retornos)
    _, sharpe, _ = _medidas(simulaciones["idea"].retornos)
    resumen = (f"{'PASA' if resultado.pasa else 'NO PASA'}: Sharpe {sharpe:.2f}, "
               f"diferencia {resultado.diferencia_anual:+.3f}, {resultado.anios_ganados}/{resultado.anios} años")
    return informe(simulaciones, resultado, anios), resumen


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=(__doc__ or "").splitlines()[0])
    parser.add_argument("idea", type=Path)
    parser.add_argument("--desde", type=int, default=2021)
    parser.add_argument("--hasta", type=int, default=ULTIMO_ANIO)
    parser.add_argument("--coste", type=float, default=0.0065, help="por lado; 0.0065 = 0,65 %% (comisión de Bit2Me y slippage)")
    args = parser.parse_args(argv)
    if args.desde > args.hasta:
        parser.error("--desde no puede ser posterior a --hasta")
    fichero = args.idea.resolve()
    if not fichero.is_relative_to(IDEAS.resolve()):  # el banco ejecuta lo que se le pasa
        parser.error("la idea tiene que estar en code/ideas/")

    huella = hashlib.sha256(fichero.read_bytes()).hexdigest()[:12]
    condiciones = f"[{args.desde}-{args.hasta}, coste {args.coste}]"
    texto, resumen, codigo = "", "ERROR: interrumpida", 0
    try:
        texto, resumen = _probar(fichero, list(range(args.desde, args.hasta + 1)), args.coste)
    except IdeaRechazada as rechazo:
        texto = resumen = f"RECHAZADA: {rechazo}"
        codigo = 1
    except Exception as error:
        resumen = f"ERROR: {type(error).__name__}: {error}"
        raise
    finally:
        ideas = registrar(fichero.stem, huella, f"{resumen} {condiciones}")
    print(f"{fichero.stem} {condiciones}\n{texto}")
    print(f"Ideas distintas probadas: {ideas}. Cuantas más, más fácil es que una parezca buena por suerte.")
    return codigo


if __name__ == "__main__":
    sys.exit(main())
