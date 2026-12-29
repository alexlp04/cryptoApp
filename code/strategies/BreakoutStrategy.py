"""Ruptura de máximos: tendencia solo en largo, pensada para velas de 12h (los periodos van en velas)."""
import pandas as pd

from strategies.BaseStrategy import BaseStrategy


class BreakoutStrategy(BaseStrategy):
    """Compra al cerrar por encima del máximo de 20 días y vende al cerrar por debajo del mínimo de 10.

    Elegida con BTC, ETH y SOL hasta 2024 (Sharpe medio 1,2). En 2025-2026, sin ajustar, quedó plana mientras
    mantener perdía más de la mitad: protege en las caídas, pero no ha demostrado que gane dinero.
    """

    ENTRY_PERIOD = 40   # 20 días
    EXIT_PERIOD = 20    # 10 días
    ATR_PERIOD = 28     # 14 días
    WARMUP_PERIOD = 60  # más que el periodo más largo: son ventanas fijas, no medias exponenciales

    STOP_ATRS = 3.0
    CANDLES_PER_DAY = 2

    def populate_indicators(self, df: pd.DataFrame) -> pd.DataFrame:
        df = df.copy()
        prev_close = df["close"].shift(1)
        true_range = pd.concat(
            [df["high"] - df["low"], (df["high"] - prev_close).abs(), (df["low"] - prev_close).abs()], axis=1,
        ).max(axis=1)
        # El rango crece con la raíz del tiempo: así el ATR de una vela pasa a ser el de un día.
        df["atr_daily"] = true_range.rolling(self.ATR_PERIOD).mean() * self.CANDLES_PER_DAY ** 0.5
        df["entry_high"] = df["high"].rolling(self.ENTRY_PERIOD).max().shift(1)
        df["exit_low"] = df["low"].rolling(self.EXIT_PERIOD).min().shift(1)
        df["dist_entrada"] = df["close"] / df["entry_high"] - 1
        df["dist_salida"] = df["close"] / df["exit_low"] - 1
        df["atr_pct"] = df["atr_daily"] / df["close"]
        return df

    def get_feature_columns(self, df: pd.DataFrame) -> list[str]:
        return ["dist_entrada", "dist_salida", "atr_pct"]  # proporciones: un precio no se compara entre años

    def should_buy(self, row) -> bool:
        return bool(row["close"] > row["entry_high"])

    def should_sell(self, row) -> bool:
        return bool(row["close"] < row["exit_low"])

    def should_close(self, row, entry_price: float) -> bool:
        return False  # el stop queda fijo en la entrada, como en vivo; no se recalcula con el ATR de cada vela

    def get_stop_loss(self, entry_price: float, row) -> float:
        return max(entry_price - self.STOP_ATRS * row["atr_daily"], entry_price * 0.05)

    def get_take_profit(self, entry_price: float, row) -> float:
        return entry_price * 100  # sin objetivo: la salida es el mínimo de 10 días
