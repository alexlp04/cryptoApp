"""Cada lunes a las 00:00 UTC, a partes iguales las 5 monedas que más han subido en 60 velas (30 días)."""
import pandas as pd

VELAS = 60
CUANTAS = 5


class Idea:
    NOMBRE = "impulso"

    def posiciones(self, panel):
        subida = panel.close / panel.close.shift(VELAS) - 1
        pesos = pd.DataFrame(float("nan"), index=subida.index, columns=subida.columns)
        lunes = (subida.index.dayofweek == 0) & (subida.index.hour == 0)
        for momento in subida.index[lunes]:
            pesos.loc[momento] = 0.0
            pesos.loc[momento, subida.loc[momento].dropna().nlargest(CUANTAS).index] = 1 / CUANTAS
        return pesos.ffill().fillna(0)
