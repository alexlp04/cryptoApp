"""La referencia: las reglas de BreakoutStrategy (stop fijo de 3 ATR desde la entrada) en todas las monedas."""
import numpy as np
import pandas as pd
from strategies.BreakoutStrategy import BreakoutStrategy


def _operar(velas: pd.DataFrame) -> tuple[list[bool], list[float]]:
    """De una moneda: si está dentro al cierre de cada vela y el stop de esa operación."""
    estrategia = BreakoutStrategy()
    dentro, stops = [], []
    stop = np.nan
    for fila in estrategia.populate_indicators(velas).to_dict("records"):
        if not np.isnan(stop):
            if fila["low"] <= stop or estrategia.should_sell(fila):
                stop = np.nan
        elif estrategia.should_buy(fila) and not np.isnan(fila["atr_daily"]):
            stop = estrategia.get_stop_loss(fila["close"], fila)
        dentro.append(not np.isnan(stop))
        stops.append(stop)
    return dentro, stops


class Idea:
    NOMBRE = "ruptura"

    def posiciones(self, panel):
        return self._tabla(panel, 0) / len(panel.close.columns)

    def stops(self, panel):
        return self._tabla(panel, 1)

    def _tabla(self, panel, cual: int) -> pd.DataFrame:
        columnas = {}
        for moneda in panel.close.columns:
            velas = pd.DataFrame({campo: getattr(panel, campo)[moneda]
                                  for campo in ("open", "high", "low", "close")}).dropna()
            columnas[moneda] = pd.Series(_operar(velas)[cual], index=velas.index, dtype=float)
        tabla = pd.DataFrame(columnas, index=panel.close.index)
        return tabla.fillna(0) if cual == 0 else tabla
