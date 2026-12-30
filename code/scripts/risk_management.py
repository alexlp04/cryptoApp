"""risk_management.py — Dimensionado de posiciones y límites de riesgo, como en una plataforma de trading.

Lo comparten el backtest y el motor en tiempo real (y Java aplica las mismas reglas en
PaperTradingService), para que un backtest y la operativa en vivo dimensionen igual.

Reglas:
  - Riesgo fijo por operación: se arriesga una fracción del equity (risk_per_trade). El tamaño sale de
    la distancia al stop:  unidades = equity * risk_per_trade / (entrada - stop).
  - Tope por posición: una sola posición no supera MAX_POSITION_FRACTION del equity (spot, sin apalancamiento).
  - Riesgo abierto total ("portfolio heat"): la suma de lo arriesgado en las posiciones abiertas no supera
    MAX_OPEN_RISK_FRACTION del equity.
  - Sin stop válido no hay operación: no se puede acotar la pérdida.
"""
from __future__ import annotations

#: Una posición no puede superar este porcentaje del equity de la estrategia.
MAX_POSITION_FRACTION: float = 0.25
#: Suma del riesgo en las posiciones abiertas, como fracción del equity.
MAX_OPEN_RISK_FRACTION: float = 0.06


def valid_stop(entry_price: float, stop_price: float | None, short: bool = False) -> bool:
    """Un stop largo es positivo y está por debajo de la entrada; el de un corto, por encima."""
    if stop_price is None or stop_price <= 0.0:
        return False
    return entry_price < stop_price if short else stop_price < entry_price


def position_size(
    equity: float,
    risk_fraction: float,
    entry_price: float,
    stop_price: float,
    max_position_fraction: float = MAX_POSITION_FRACTION,
    short: bool = False,
    available: float | None = None,
) -> float:
    """Unidades a operar: las que pierden equity*risk_fraction si salta el stop, con el tope por posición.

    Un corto se dimensiona igual (el tope es sobre el nocional); no hay apalancamiento.
    available: dinero que no está en otras posiciones; el nocional tampoco lo supera.
    Devuelve 0.0 si algún dato no permite dimensionar (equity o entrada no positivos, stop inválido).
    """
    if equity <= 0 or entry_price <= 0 or not valid_stop(entry_price, stop_price, short):
        return 0.0
    by_risk = equity * risk_fraction / abs(entry_price - stop_price)
    cap = equity * max_position_fraction
    if available is not None:
        cap = min(cap, max(available, 0.0))
    return min(by_risk, cap / entry_price)


def risk_amount(units: float, entry_price: float, stop_price: float) -> float:
    """Dinero que se pierde si salta el stop (sin comisiones)."""
    return units * abs(entry_price - stop_price)


def exceeds_open_risk(equity: float, open_risk: float, new_risk: float) -> bool:
    """¿Abrir dejaría más riesgo abierto que MAX_OPEN_RISK_FRACTION del equity? (RiskRules.superaRiesgoAbierto)."""
    # La tolerancia es para que tres riesgos del 2 % quepan en el 6 %: en coma flotante la suma puede pasarse.
    return open_risk + new_risk > equity * MAX_OPEN_RISK_FRACTION * (1 + 1e-9)


def strategy_levels(strategy, entry_price: float, row, short: bool = False) -> tuple[float, float] | None:
    """(stop, take_profit) que la estrategia fija para esta entrada, o None si no hay un stop válido."""
    try:
        if short:
            stop = float(strategy.get_short_stop_loss(entry_price, row))
            take_profit = float(strategy.get_short_take_profit(entry_price, row))
        else:
            stop = float(strategy.get_stop_loss(entry_price, row))
            take_profit = float(strategy.get_take_profit(entry_price, row))
    except (AttributeError, TypeError, ValueError, KeyError, IndexError):
        return None  # incluye una columna de indicador que la fila no trae
    return (stop, take_profit) if valid_stop(entry_price, stop, short) else None


def protective_exit_long(
    open_: float, high: float, low: float, stop: float, take_profit: float,
) -> tuple[float, bool] | None:
    """Salida por stop o por objetivo dentro de la vela: (precio, aplica_slippage), o None.

    Orden pesimista: si la misma vela toca el stop y el objetivo, se asume que saltó primero el stop
    (con velas no se sabe el orden real). Un hueco más allá del nivel se ejecuta a la apertura:
    el stop es una orden a mercado (con slippage), el objetivo una orden límite (sin él).
    """
    if low <= stop:
        return min(open_, stop), True
    if high >= take_profit:
        return max(open_, take_profit), False
    return None


def protective_exit_short(
    open_: float, high: float, low: float, stop: float, take_profit: float,
) -> tuple[float, bool] | None:
    """Como protective_exit_long para un corto: el stop está por encima (compra a mercado) y el objetivo por debajo."""
    if high >= stop:
        return max(open_, stop), True
    if low <= take_profit:
        return min(open_, take_profit), False
    return None


# =============================================================================
# UTILIDADES DE CARPETA Y CSV
# =============================================================================


def signal_actions(side: str | None, buy: bool, sell: bool, short: bool = False, cover: bool = False) -> list[str]:
    """Acciones a emitir según la posición abierta (side: None, "long" o "short") y las señales de la estrategia.

    Cerrar un largo y abrir un corto (o al revés) en la misma vela es un giro: dos acciones seguidas.
    """
    if side == "long":
        if not sell:
            return []
        return ["SELL", "SHORT"] if short else ["SELL"]
    if side == "short":
        if not cover:
            return []
        return ["COVER", "BUY"] if buy else ["COVER"]
    return ["BUY"] if buy else ["SHORT"] if short else []


class PositionTracker:
    """Posición abierta (larga o corta) de un símbolo en el motor en tiempo real, con sus órdenes protectoras.

    El motor emite BUY/SELL/SHORT/COVER a Java, que es quien lleva la contabilidad; esto solo recuerda el
    stop y el objetivo para disparar la salida en cuanto el precio los toca (una plataforma real los deja
    como órdenes en el mercado; aquí se vigilan en cada mensaje del stream).

    El motor da por hecha su propia señal; lo que de verdad hay abierto lo sabe Java, y se corrige con `sync`.
    """

    def __init__(self, positions: dict | None = None):
        self._levels: tuple[float, float] | None = None
        self._side: str | None = None
        self._stopped_at: int | None = None  # vela de la última salida por stop u objetivo
        self._seen: tuple[int, float, float] | None = None  # (vela, máximo, mínimo) del último mensaje
        if positions:
            self.sync(positions, None)

    @property
    def is_open(self) -> bool:
        return self._levels is not None

    @property
    def side(self) -> str | None:
        """None sin posición, "long" o "short"."""
        return self._side

    def open(self, stop: float, take_profit: float, side: str = "long") -> None:
        self._levels = (stop, take_profit)
        self._side = side

    def close(self, stopped_at: int | None = None) -> None:
        """stopped_at: timestamp de la vela en la que saltó el stop o el objetivo (None si cierra la estrategia)."""
        self._levels = None
        self._side = None
        if stopped_at is not None:
            self._stopped_at = stopped_at

    def sync(self, position: dict | None, stopped_at_candle: int | None) -> None:
        """Queda como dice Java: con `position` (stop, take_profit y side) abierta; con None, cerrada.

        stopped_at_candle: vela del último stop u objetivo según Java.
        """
        was_open = self.is_open
        if position:
            self.open(float(position["stop"]), float(position["take_profit"]),
                      "short" if position.get("side") == "SHORT" else "long")
        else:
            self.close()
        # Si la salida la emitió el propio motor, su vela es más exacta que la hora de Java: no se pisa.
        if stopped_at_candle is not None and (was_open or self._stopped_at is None):
            self._stopped_at = stopped_at_candle

    def actions(self, candle_ts: int, buy: bool, sell: bool, short: bool = False, cover: bool = False) -> list[str]:
        """signal_actions para la posición abierta. Tras un stop u objetivo no se reentra en esa vela, como en el backtest."""
        if candle_ts == self._stopped_at:
            return []
        return signal_actions(self._side, buy, sell, short, cover)

    def stop_hit_in_candle(self, open_: float, high: float, low: float) -> float | None:
        """Precio de salida si el rango de una vela pasada tocó el stop (si abrió más allá, la apertura), o None.

        El objetivo no se mira hacia atrás: en real solo lo vigila la app, así que si no estaba mirando se perdió.
        """
        if self._levels is None:
            return None
        stop, take_profit = self._levels
        hit = (protective_exit_short if self._side == "short" else protective_exit_long)(
            open_, high, low, stop, take_profit)
        if hit is None:
            return None
        price, is_stop = hit
        return price if is_stop else None

    def first_missed_stop(self, candles: list[dict]) -> tuple[float, int] | None:
        """(precio de salida, timestamp) de la primera vela sin vigilar en la que saltó el stop, o None."""
        for candle in candles:
            price = self.stop_hit_in_candle(candle["open"], candle["high"], candle["low"])
            if price is not None:
                return price, int(candle["timestamp"])
        return None

    def new_extremes(self, candle_ts: int, high: float, low: float) -> tuple[float | None, float | None]:
        """(máximo, mínimo) que este mensaje añade a lo ya visto; None en el que no ha cambiado.

        Se le pasa cada mensaje, haya o no posición: así lo anterior a una compra ya está visto y no la cierra.
        Del primer mensaje del proceso no se sabe cuándo pasó su rango, así que solo se recuerda.
        """
        seen, self._seen = self._seen, (candle_ts, high, low)
        if seen is None:
            return None, None
        seen_ts, seen_high, seen_low = seen
        if candle_ts != seen_ts:
            return high, low
        return (high if high > seen_high else None), (low if low < seen_low else None)

    def protective_exit(
        self, price: float, target_allowed: bool = True,
        spike: tuple[float | None, float | None] = (None, None),
    ) -> tuple[float, str] | None:
        """(precio de salida, motivo) si el precio actual toca el stop o el objetivo, si no None.

        El stop es una orden a mercado: sale al precio actual (que puede estar más allá del stop si hubo
        hueco). El objetivo es una orden límite: sale a su precio.

        spike: lo que devuelve new_extremes. El stop vive en el exchange, así que un pico entre dos mensajes
        que lo toca ya lo ha vendido, a su precio. El objetivo lo vigila la app: un pico así se pierde.
        target_allowed: False mientras no se ha revisado el pasado; antes del objetivo pudo saltar el stop.
        """
        if self._levels is None:
            return None
        stop, take_profit = self._levels
        sign = -1.0 if self._side == "short" else 1.0  # en un corto todo se mira al revés
        if sign * price <= sign * stop:
            return price, "STOP"
        extreme = spike[0] if self._side == "short" else spike[1]  # el que va contra la posición
        if extreme is not None and sign * extreme <= sign * stop:
            return stop, "STOP"
        if target_allowed and sign * price >= sign * take_profit:
            return take_profit, "TARGET"
        return None
