"""Estrategia y datos externos para los tests de entrenamiento y optimización (velas horarias desde 2023-11-14)."""
from __future__ import annotations

from datetime import date, timedelta

from strategies.BaseStrategy import BaseStrategy


class EstrategiaConMiedo(BaseStrategy):
    """No define get_feature_columns: ext_miedo_codicia tiene que entrar sola."""
    EXTERNAL_DATA = ("miedo_codicia",)
    WARMUP_PERIOD = 30

    def populate_indicators(self, df):
        df = df.copy()
        df["ret_1"] = df["close"].pct_change()
        return df

    def should_buy(self, row):
        return row["ret_1"] > 0

    def should_sell(self, row):
        return row["ret_1"] < 0

    def get_stop_loss(self, entry_price, row):
        return entry_price * 0.95

    def get_take_profit(self, entry_price, row):
        return entry_price * 1.1


def miedo_desde(primer_dia: str, dias: int = 45) -> dict:
    fechas = [(date.fromisoformat(primer_dia) + timedelta(days=i)).isoformat() for i in range(dias)]
    return {"nombre": ["miedo_codicia"] * dias, "moneda": [""] * dias, "fecha": fechas,
            "valor": [float(20 + i) for i in range(dias)], "visto_en": [0] * dias}
