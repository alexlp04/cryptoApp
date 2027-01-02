"""external_features.py — La regla única de qué valor de cada dato externo ve una estrategia en cada vela.

La usan los motores y el banco: así backtest, entrenamiento y vivo ven lo mismo. De cada día vale la última
versión vista antes de `disponible_desde` (si todas son posteriores, la primera), desde esa hora y hasta 7 días
después si no llega otra fecha más nueva.
"""
from __future__ import annotations

from datetime import date

import external_data
import numpy as np
import pandas as pd
from shared_utils import INTERVAL_MS

# Sin dato nuevo en este tiempo, el último deja de valer: cubre fines de semana y festivos.
CADUCIDAD_MS = 7 * 86_400_000
DIVISAS = ("USDT", "USDC", "FDUSD", "TUSD", "BUSD", "EUR", "USD", "BTC", "ETH", "BNB")


def series_de(strategy) -> tuple[str, ...]:
    """Las series que declara la estrategia en EXTERNAL_DATA, comprobadas."""
    series = getattr(strategy, "EXTERNAL_DATA", ())
    if isinstance(series, str):
        raise ValueError(f"EXTERNAL_DATA debe ser una tupla, no el texto {series!r} (¿falta la coma?)")  # noqa: TRY004 - el mismo error que un nombre mal escrito
    desconocidas = [nombre for nombre in series if nombre not in external_data.RETRASO_DIAS]
    if desconocidas:
        raise ValueError(f"EXTERNAL_DATA con series desconocidas: {desconocidas}. "
                         f"Las válidas son {', '.join(external_data.RETRASO_DIAS)}")
    return tuple(series)


def moneda_de(simbolo: str) -> str:
    """La moneda de un par: BTCEUR y BTCUSDT dan BTC."""
    for moneda in external_data.MONEDAS:
        if simbolo.startswith(moneda) and simbolo[len(moneda):] in DIVISAS:
            return moneda
    raise ValueError(f"No hay datos externos por moneda para {simbolo}")


def _moneda_de_la_serie(nombre: str, simbolo: str) -> str:
    return moneda_de(simbolo) if nombre == "funding" else ""  # las demás son comunes a todas


def filas_sin_dato(strategy, df: pd.DataFrame) -> np.ndarray | None:
    """True en las filas a las que les falta algún dato; None si la estrategia no usa ninguno."""
    columnas = [f"ext_{nombre}" for nombre in series_de(strategy)]
    return df[columnas].isna().any(axis=1).to_numpy() if columnas else None


class DatosExternos:
    """Los datos externos que han llegado, listos para preguntar qué se veía en cada momento."""

    def __init__(self, tabla: dict | None = None):
        # (nombre, moneda) -> (versión elegida de cada fecha, desde cuándo vale cada una, sus valores)
        self._series: dict[tuple[str, str], tuple[dict, np.ndarray, np.ndarray]] = {}
        self.anadir(tabla)

    def anadir(self, tabla: dict | None) -> None:
        """Suma filas a lo que ya había. La llama un solo hilo; se puede leer a la vez desde otro."""
        if not tabla:
            return
        tocadas: dict[tuple[str, str], dict[date, tuple[tuple[bool, int], int, float]]] = {}
        filas = zip(tabla["nombre"], tabla["moneda"], tabla["fecha"], tabla["valor"], tabla["visto_en"],
                    strict=True)
        for nombre, moneda, dia, valor, visto_en in filas:
            elegidas = tocadas.get((nombre, moneda))
            if elegidas is None:
                previa = self._series.get((nombre, moneda))
                elegidas = tocadas[nombre, moneda] = dict(previa[0]) if previa else {}
            fecha = date.fromisoformat(dia)
            desde = int(external_data.disponible_desde(nombre, fecha).timestamp() * 1000)
            a_tiempo = visto_en <= desde
            # Gana la mayor preferencia: la última vista a tiempo y, si no hay ninguna, la primera tardía.
            preferencia = (a_tiempo, visto_en if a_tiempo else -visto_en)
            if fecha not in elegidas or preferencia >= elegidas[fecha][0]:
                elegidas[fecha] = (preferencia, desde, float(valor))

        nuevas = dict(self._series)
        for clave, elegidas in tocadas.items():
            orden = [elegidas[fecha] for fecha in sorted(elegidas)]
            nuevas[clave] = (elegidas, np.array([desde for _, desde, _ in orden], dtype=np.int64),
                             np.array([valor for _, _, valor in orden], dtype=float))
        self._series = nuevas  # de una asignación: quien lee ve lo de antes o lo nuevo, nunca a medias

    def valores(self, nombre: str, moneda: str, cierres_ms: np.ndarray) -> np.ndarray:
        """Lo que se veía en cada momento (NaN si no había dato válido). `moneda` vacía en las series comunes."""
        cierres = np.asarray(cierres_ms, dtype=np.int64)
        serie = self._series.get((nombre, moneda))
        if serie is None:
            return np.full(cierres.shape, np.nan)
        _, desde, valores = serie
        ultimo = np.searchsorted(desde, cierres, side="right") - 1  # -1: aún no valía ninguno
        vale = (ultimo >= 0) & (cierres - desde[ultimo] <= CADUCIDAD_MS)
        return np.where(vale, valores[ultimo], np.nan)

    def enriquecer(self, strategy, df: pd.DataFrame, symbol: str, timeframe: str | None) -> pd.DataFrame:
        """Añade las columnas ext_* (lo visto al cierre de cada vela) y calcula los indicadores."""
        series = series_de(strategy)
        if series:
            if timeframe not in INTERVAL_MS:
                raise ValueError(f"Con EXTERNAL_DATA hace falta un timeframe válido, no {timeframe!r}: "
                                 "de él sale el cierre de cada vela")
            cierres = df["timestamp"].to_numpy(dtype=np.int64) + INTERVAL_MS[timeframe]
            df = df.copy()
            for nombre in series:
                df[f"ext_{nombre}"] = self.valores(nombre, _moneda_de_la_serie(nombre, symbol), cierres)
        return strategy.populate_indicators(df)

    def exigir(self, strategy, symbol: str) -> None:
        """Error si de una serie de la estrategia no hay ni un dato: si no, se vería como que no quiso comprar.

        Es para backtest, entrenamiento y optimización. En vivo no: allí solo se deja de comprar.
        """
        faltan = []
        for nombre in series_de(strategy):
            moneda = _moneda_de_la_serie(nombre, symbol)
            if (nombre, moneda) not in self._series:
                faltan.append(f"{nombre} de {moneda}" if moneda else nombre)
        if faltan:
            raise ValueError(f"No hay ningún dato de {', '.join(faltan)}: haz fetch")

    def sin_dato(self, strategy, symbol: str, momento_ms: int) -> list[str]:
        """Las series de la estrategia que en ese momento no tienen un valor válido."""
        momento = np.array([momento_ms])
        return [nombre for nombre in series_de(strategy)
                if np.isnan(self.valores(nombre, _moneda_de_la_serie(nombre, symbol), momento)[0])]


def datos_de(strategy, tabla: dict | None) -> DatosExternos:
    """Lo que manda Java, listo para la estrategia. Si no declara EXTERNAL_DATA ni se lee: no cambia nada."""
    return DatosExternos(tabla if series_de(strategy) else None)
