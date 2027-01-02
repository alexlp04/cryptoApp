"""
backtest_engine.py — Motor compartido de simulación de trading.

Contiene la lógica central de backtesting extraída de engine_backtest.py para
ser reutilizada por otros engines (engine_optimize.py, engine_train.py, etc.)
sin duplicar código.

Funciones públicas:
  - crear_carpeta_estrategia(nombre_estrategia) -> str
  - guardar_trade_a_csv(carpeta, symbol, timeframe, trade) -> None
  - run_backtest(strategy, df, symbol, carpeta, timeframe, escribir_trades) -> tuple
  - run_backtest_with_predictions(strategy, df, predictions, symbol) -> dict
  - run_portfolio(strategy, monedas, fee_rate, slippage) -> dict: varias monedas con un solo capital, como en vivo
  - moneda_clasica / moneda_con_predicciones -> Moneda: lo que se le pasa a run_portfolio
"""
from __future__ import annotations

import contextlib
import csv
import heapq
import logging
import os
import sys
from collections.abc import Callable, Iterator
from dataclasses import dataclass
from datetime import UTC, datetime
from itertools import groupby
from operator import itemgetter
from typing import Any

import numpy as np
import pandas as pd
from backtest_report import equity_metrics, informe_cartera
from external_features import DatosExternos, filas_sin_dato
from model_loader import NEUTRAL
from risk_management import (
    exceeds_open_risk,
    position_size,
    protective_exit_long,
    protective_exit_short,
    risk_amount,
    strategy_levels,
    valid_stop,
)

# =============================================================================
# CONFIGURACIÓN DE RUTAS
# =============================================================================
current_dir = os.path.dirname(os.path.abspath(__file__))
code_dir = os.path.dirname(current_dir)
project_root = os.path.dirname(code_dir)

results_root = os.path.join(project_root, "results")  # se crea al guardar (crear_carpeta_estrategia)

if code_dir not in sys.path:
    sys.path.insert(0, code_dir)


logger = logging.getLogger(__name__)

# Capital y riesgo por defecto cuando la estrategia no tiene valores explícitos
DEFAULT_CAPITAL: float = 10_000.0
_DEFAULT_RISK: float = 0.02

# Costes de ejecución por defecto (Bit2Me a mercado: 0,6 % de comisión por lado; y 0,05 % de slippage).
# Sin ellos el backtest sobrestima el rendimiento, sobre todo en timeframes cortos.
DEFAULT_FEE_RATE: float = 0.006
DEFAULT_SLIPPAGE: float = 0.0005
#: Cómo se ejecutan las señales de la estrategia: a mercado (llena al cierre con slippage) u orden límite
#: (llena solo si el precio la atraviesa en la vela siguiente, sin slippage). Stops siempre a mercado.
EXECUTION_MODES: tuple[str, ...] = ("market", "limit")
#: profit_factor cuando no hay pérdidas (inf no se serializa bien en JSON/CSV).
PROFIT_FACTOR_CAP: float = 999.0

# Vocabulario del campo 'resultado' del CSV de stats. Este modulo es la fuente de
# verdad: el paper trading en vivo (PaperTradingService) escribe en el mismo fichero
# y replica estos valores en AppConstants.RESULTADO_*. Mantenerlos sincronizados.
RESULTADO_GANANCIA: str = "GANANCIA"
RESULTADO_PERDIDA: str = "PERDIDA"
RESULTADO_NEUTRO: str = "NEUTRO"


# =============================================================================
# HELPERS PRIVADOS DE GESTIÓN DE POSICIÓN
# =============================================================================

def crear_carpeta_estrategia(nombre_estrategia: str) -> str:
    """Crea la carpeta para resultados de la estrategia y devuelve la ruta."""
    estrategia_dir = os.path.join(results_root, nombre_estrategia)
    os.makedirs(estrategia_dir, exist_ok=True)
    return estrategia_dir


def _ruta_trades(carpeta_estrategia: str, symbol: str, timeframe: str) -> str:
    return os.path.join(carpeta_estrategia, f"{symbol}-{timeframe}-trades_backtest.csv")


def borrar_trades_csv(carpeta_estrategia: str, symbol: str, timeframe: str) -> None:
    """Quita el CSV de un backtest anterior: guardar_trade_a_csv añade al final."""
    with contextlib.suppress(FileNotFoundError):
        os.remove(_ruta_trades(carpeta_estrategia, symbol, timeframe))


def guardar_trade_a_csv(carpeta_estrategia: str, symbol: str, timeframe: str, trade: dict) -> None:
    """Escribe un trade individual a CSV en streaming (sin acumular en memoria)."""
    archivo = _ruta_trades(carpeta_estrategia, symbol, timeframe)
    archivo_existe = os.path.exists(archivo)

    try:
        with open(archivo, "a", newline="", encoding="utf-8") as f:
            writer = csv.writer(f)
            if not archivo_existe:
                writer.writerow(["symbol", "timeframe", "side", "price",
                                  "timestamp", "pnl", "capital"])
            writer.writerow([
                symbol,
                timeframe,
                trade.get("side", ""),
                trade.get("price", ""),
                trade.get("timestamp", ""),
                trade.get("pnl", ""),
                trade.get("capital", ""),
            ])
    except OSError as exc:
        logger.error("Error escribiendo trade a CSV: %s", exc)
        raise


# =============================================================================
# SIMULACIÓN: UN SOLO BUCLE PARA UNA MONEDA O VARIAS
# =============================================================================

#: Señal de entrada: (índice de la vela, fila como dict si se pide) -> bool. La de salida recibe además la entrada.
EntrySignal = Callable[[int, Callable[[], dict]], bool]
ExitSignal = Callable[[int, Callable[[], dict], float], bool]


@dataclass
class Moneda:
    """Una moneda a simular: sus velas ya enriquecidas con indicadores y sus señales."""
    symbol: str
    df: pd.DataFrame
    entry_signal: EntrySignal
    exit_signal: ExitSignal
    short_entry_signal: EntrySignal | None = None
    short_exit_signal: ExitSignal | None = None
    velas_sin_externos: int = 0  # velas en las que no se podía comprar por falta de datos externos


def _solo_con_datos(senal: Callable[..., Any], sin_dato: np.ndarray) -> Callable[..., bool]:
    """La señal, callada en las velas sin datos externos."""
    return lambda i, *resto: not sin_dato[i] and bool(senal(i, *resto))


class _EstadoMoneda:
    """Lo que una moneda lleva durante la simulación: vela actual, posición, órdenes pendientes y resultados."""

    def __init__(self, moneda: Moneda, capital: float):
        self.moneda = moneda
        self.symbol = moneda.symbol
        df = moneda.df
        self.cols = df.columns.tolist()
        self.close_idx = self.cols.index("close")
        self.ts_idx = self.cols.index("timestamp") if "timestamp" in self.cols else None
        self.ohl_idx = ([self.cols.index(c) for c in ("open", "high", "low")]
                        if {"open", "high", "low"} <= set(self.cols) else None)
        self.shorts = moneda.short_entry_signal is not None and moneda.short_exit_signal is not None
        self.ultima = len(df) - 1

        self.i = 0  # vela actual
        self.vals: tuple = ()
        # En qué vela pasó cada cosa por última vez: así no hay nada que reiniciar en cada vela.
        self.filled_i = self.stopped_i = self.closed_i = -1

        self.in_position = False
        self.short = False  # lado de la posición abierta
        self.entry_price = self.entry_fill = self.size = self.stop_price = self.take_profit = 0.0
        self.notional = self.risk = 0.0
        self.unrealized = 0.0
        self.pending_buy: tuple[float, tuple[float, float]] | None = None  # (precio límite, (stop, objetivo))
        self.pending_sell: float | None = None

        self.capital = capital  # su propia curva: el capital inicial más lo que ella gana o pierde
        self.capital_history = [capital]
        self.equity: list[float] = []
        self.trade_count = self.op_ganadas = self.op_perdidas = 0
        self.pos_pnl = self.neg_pnl = 0.0
        self.skipped_no_stop = self.missed_entries = 0

    def velas(self) -> Iterator[tuple]:
        """Tuplas planas: sin dict por vela salvo que una señal lo pida."""
        return self.moneda.df.itertuples(index=False, name=None)

    @property
    def price(self) -> float:
        """Cierre de la vela actual (o de la última, si hoy esta moneda no tiene)."""
        return float(self.vals[self.close_idx])

    @property
    def timestamp(self) -> int:
        return int(self.vals[self.ts_idx]) if self.ts_idx is not None else 0

    def rango(self) -> tuple[float, float, float]:
        """(apertura, máximo, mínimo) de la vela actual; sin esas columnas, el cierre."""
        if self.ohl_idx is None:
            return self.price, self.price, self.price
        o, h, low = self.ohl_idx
        return float(self.vals[o]), float(self.vals[h]), float(self.vals[low])

    def row(self) -> dict:
        return dict(zip(self.cols, self.vals, strict=True))

    def valorar(self, slippage: float) -> None:
        """Lo no realizado de la posición abierta al cierre de esta vela."""
        close = float(self.vals[self.close_idx])  # sin la propiedad price: corre en cada vela con posición
        if self.short:
            self.unrealized = self.size * (self.entry_fill - close * (1 + slippage))
        else:
            self.unrealized = self.size * (close * (1 - slippage) - self.entry_fill)


class _Cartera:
    """El dinero que comparten las monedas y las reglas para gastarlo (las de PaperTradingService y RiskRules)."""

    def __init__(self, strategy, monedas: list[Moneda], fee_rate: float, slippage: float, limit: bool,
                 on_trade: Callable[..., None] | None):
        self.strategy = strategy
        self.fee_rate, self.slippage, self.limit, self.on_trade = fee_rate, slippage, limit, on_trade
        self.inicial = float(getattr(strategy, "capital", DEFAULT_CAPITAL))
        self.capital = self.inicial  # más lo ya cerrado; lo no realizado no cuenta para dimensionar
        self.risk_per_trade = float(getattr(strategy, "risk_per_trade", _DEFAULT_RISK))
        self.estados = [_EstadoMoneda(m, self.inicial) for m in monedas]
        self.operaciones: list[tuple[int, float]] = []  # (timestamp de cierre, comisiones pagadas)
        self.instantes: list[int] = []
        self.curva: list[float] = []
        self.rechazadas_riesgo = self.rechazadas_capital = 0

    def abrir(self, m: _EstadoMoneda, fill: float, levels: tuple[float, float], reference: float,
              is_short: bool = False) -> bool:
        """Abre si el stop, el dinero libre y el riesgo abierto lo permiten; reference es el precio del trade."""
        stop, take_profit = levels
        if not valid_stop(fill, stop, is_short):  # p. ej. un hueco dejó el precio por debajo del stop
            m.skipped_no_stop += 1
            return False
        ocupado = riesgo_abierto = 0.0
        for e in self.estados:
            if e.in_position:
                ocupado += e.notional
                riesgo_abierto += e.risk
        libre = self.capital - ocupado
        if libre <= self.capital * 1e-9:  # restos del redondeo: en Java (BigDecimal) serían cero
            libre = 0.0
        size = position_size(self.capital, self.risk_per_trade, fill, stop, short=is_short, available=libre)
        if size <= 0:
            self.rechazadas_capital += 1
            return False
        risk = risk_amount(size, fill, stop)
        if exceeds_open_risk(self.capital, riesgo_abierto, risk):
            self.rechazadas_riesgo += 1
            return False

        m.in_position, m.short = True, is_short
        m.size, m.entry_fill, m.entry_price = size, fill, reference
        m.stop_price, m.take_profit = stop, take_profit
        m.notional, m.risk = size * fill, risk
        m.trade_count += 1
        if self.on_trade:
            self.on_trade(m.symbol, "SHORT" if is_short else "BUY", reference, m.timestamp, None, None)
        return True

    def cerrar(self, m: _EstadoMoneda, price: float, slip: float) -> None:
        exit_fill = price * (1 + slip) if m.short else price * (1 - slip)
        fee = self.fee_rate * m.size * (m.entry_fill + exit_fill)
        # Un corto gana lo que baja el precio: el mismo cierre con entrada y salida intercambiadas.
        entry_leg, exit_leg = (exit_fill, m.entry_fill) if m.short else (m.entry_fill, exit_fill)
        pnl = m.size * (exit_leg - entry_leg) - fee
        self.capital += pnl
        m.capital += pnl
        if pnl > 0:
            m.op_ganadas += 1
            m.pos_pnl += pnl
        elif pnl < 0:
            m.op_perdidas += 1
            m.neg_pnl += -pnl
        m.in_position, m.closed_i = False, m.i
        m.unrealized = 0.0
        m.trade_count += 1
        m.capital_history.append(m.capital)
        self.operaciones.append((m.timestamp, fee))
        if self.on_trade:
            self.on_trade(m.symbol, "COVER" if m.short else "SELL", price, m.timestamp, pnl, self.capital)

    def ordenes_en_mercado(self, m: _EstadoMoneda) -> None:
        """Lo que ocurre dentro de la vela: la orden límite pendiente, el stop, el objetivo y la venta límite."""
        if m.pending_buy is not None:
            limit_price, levels = m.pending_buy
            m.pending_buy = None
            self._resolver_compra_limite(m, limit_price, levels)
        if m.in_position:
            self._resolver_salidas(m)

    def _resolver_compra_limite(self, m: _EstadoMoneda, limit_price: float, levels: tuple[float, float]) -> None:
        """La orden dejada en la vela anterior se llena, o caduca, en esta."""
        open_, _, low = m.rango()
        if low >= limit_price:
            m.missed_entries += 1
            return
        fill = min(open_, limit_price)  # un hueco a la baja mejora el precio
        if self.abrir(m, fill, levels, fill):
            m.filled_i = m.i

    def _resolver_salidas(self, m: _EstadoMoneda) -> None:
        """El stop, el objetivo o la venta límite pendiente de una posición abierta."""
        open_, high, low = m.rango()
        # Stop y objetivo son órdenes que viven en el mercado: se evalúan con el rango de la vela,
        # no solo con su cierre.
        hit = None
        if m.ohl_idx is not None:
            protect = protective_exit_short if m.short else protective_exit_long
            hit = protect(open_, high, low, m.stop_price, m.take_profit)
        if hit is not None:
            m.stopped_i = m.i
            m.pending_sell = None
            self.cerrar(m, hit[0], self.slippage if hit[1] else 0.0)
        elif m.filled_i != m.i and m.pending_sell is not None:
            sell_at, m.pending_sell = m.pending_sell, None
            if high > sell_at:
                self.cerrar(m, max(open_, sell_at), 0.0)

    def decidir(self, m: _EstadoMoneda) -> None:
        """Lo que la estrategia decide al cierre de la vela: primero salir y después entrar."""
        # la vela del relleno no evalúa salidas por señal: acaba de entrar
        if m.in_position and m.filled_i != m.i:
            self._salir_por_senal(m)
        # Tras un stop no se reentra en la misma vela; tras una salida por señal solo si hay cortos (giro).
        if m.in_position or m.stopped_i == m.i or (m.closed_i == m.i and not m.shorts):
            return
        self._entrar_por_senal(m)

    def _salir_por_senal(self, m: _EstadoMoneda) -> None:
        leaving = m.moneda.short_exit_signal if m.short else m.moneda.exit_signal
        if leaving is None or not leaving(m.i, m.row, m.entry_price):
            return
        if self.limit:  # shortcut: should_close también va como límite pasivo; separarlo si una estrategia lo usa de stop
            m.pending_sell = m.price
        else:
            self.cerrar(m, m.price, self.slippage)

    def _entrar_por_senal(self, m: _EstadoMoneda) -> None:
        moneda = m.moneda
        if moneda.entry_signal(m.i, m.row):
            is_short = False
        elif moneda.short_entry_signal is not None and moneda.short_entry_signal(m.i, m.row):
            is_short = True
        else:
            return
        levels = strategy_levels(self.strategy, m.price, m.row(), short=is_short)
        if levels is None:
            m.skipped_no_stop += 1
        elif self.limit:
            m.pending_buy = (m.price, levels)  # strategy_levels ya validó el stop contra este precio
        else:
            fill = m.price * (1 - self.slippage) if is_short else m.price * (1 + self.slippage)
            self.abrir(m, fill, levels, m.price, is_short)

    def stats(self, m: _EstadoMoneda) -> dict[str, Any]:
        timestamps = m.moneda.df["timestamp"].to_numpy() if "timestamp" in m.cols else None
        stats = _calculate_backtest_stats(
            self.strategy, m.capital, m.capital_history, 0.0,  # la caída sale de la curva por vela
            m.moneda.df, m.symbol, m.trade_count, m.op_ganadas, m.op_perdidas, m.pos_pnl, m.neg_pnl,
            equity=np.asarray(m.equity, dtype=float), timestamps=timestamps,
        )
        stats["velas_sin_externos"] = m.moneda.velas_sin_externos
        return stats


def _instantes(estados: list[_EstadoMoneda]) -> Iterator[list[_EstadoMoneda]]:
    """Por cada instante, en orden: las monedas que tienen vela en él (ya cargada), en el orden pedido."""
    if len(estados) == 1:  # sin mezclar ni agrupar: es el caso del entrenamiento y la optimización, y se nota
        solo = estados[0]
        presentes = [solo]
        for i, vals in enumerate(solo.velas()):
            solo.i, solo.vals = i, vals
            yield presentes
        return

    def velas(orden: int, m: _EstadoMoneda) -> Iterator[tuple[int, int, int, tuple]]:
        for i, vals in enumerate(m.velas()):
            yield (int(vals[m.ts_idx]) if m.ts_idx is not None else i), orden, i, vals  # sin fechas, por orden

    mezcladas = heapq.merge(*(velas(orden, m) for orden, m in enumerate(estados)))
    for _, grupo in groupby(mezcladas, key=itemgetter(0)):
        presentes = []
        for _, orden, i, vals in grupo:
            m = estados[orden]
            m.i, m.vals = i, vals
            presentes.append(m)
        yield presentes


def _simulate(
    strategy,
    monedas: list[Moneda],
    fee_rate: float,
    slippage: float,
    execution: str = "market",
    on_trade: Callable[..., None] | None = None,
    con_curva: bool = False,
) -> _Cartera:
    """
    Simula longs (y cortos si la moneda trae sus señales) con un solo capital. Es el único bucle de backtesting:
    el modo clásico y el modo IA solo difieren en las señales, y una moneda sola es una cartera de una.

    En cada instante, dos pasadas en el orden de `monedas`: primero lo que vive en el mercado (orden límite, stop,
    objetivo) y después las decisiones al cierre (salida y entrada). Así un stop libera dinero y riesgo antes
    de las compras. A la moneda que se le acaban las velas se le cierra la posición a su último precio.

    execution="limit": la señal deja una orden límite al precio de cierre que vive una sola vela. Una compra
    se llena si el mínimo de la vela siguiente baja de ese precio, y una venta si el máximo lo supera (estricto:
    tocarlo no basta, no se sabe la posición en la cola). Si no se llena, caduca y la estrategia decide otra vez.
    Es el sesgo de selección real de una orden pasiva: se llena sobre todo cuando el precio va en tu contra.

    on_trade(symbol, side, price, timestamp, pnl, capital_de_la_cartera).
    con_curva: anotar la curva conjunta (solo la usa el informe de cartera).
    """
    if execution not in EXECUTION_MODES:
        raise ValueError(f"execution inválido: {execution!r} (usa {', '.join(EXECUTION_MODES)})")
    limit = execution == "limit"
    if limit and any(m.short_entry_signal is not None for m in monedas):
        raise ValueError("execution='limit' no admite cortos: usa 'market'")
    cartera = _Cartera(strategy, monedas, fee_rate, slippage, limit, on_trade)
    estados = cartera.estados

    for presentes in _instantes(estados):
        for m in presentes:
            if m.in_position or m.pending_buy is not None:
                cartera.ordenes_en_mercado(m)
        for m in presentes:
            cartera.decidir(m)
            if m.in_position:
                if m.i == m.ultima:  # se le acaban las velas: cierra y libera el dinero
                    cartera.cerrar(m, m.price, slippage)
                else:
                    m.valorar(slippage)
            m.equity.append(m.capital + m.unrealized)

        if con_curva:
            total = cartera.capital
            for m in estados:  # la que hoy no tiene vela conserva lo de su último precio
                total += m.unrealized
            cartera.instantes.append(presentes[0].timestamp)
            cartera.curva.append(total)

    for m in estados:
        if m.missed_entries:
            logger.info("%s: %d órdenes límite de compra caducaron sin llenarse", m.symbol, m.missed_entries)
        if m.skipped_no_stop:
            logger.warning("%s: %d señales de compra descartadas porque la estrategia no dio un stop válido "
                           "(por debajo de la entrada): sin stop no se puede dimensionar el riesgo",
                           m.symbol, m.skipped_no_stop)
    if cartera.rechazadas_riesgo or cartera.rechazadas_capital:
        logger.info("Compras rechazadas: %d por riesgo abierto y %d por falta de dinero libre",
                    cartera.rechazadas_riesgo, cartera.rechazadas_capital)
    return cartera


# =============================================================================
# MOTOR DE BACKTESTING (versión completa con señales de estrategia)
# =============================================================================

def moneda_clasica(strategy, symbol: str, df: pd.DataFrame) -> Moneda:
    """Moneda con las señales de la estrategia. df ya enriquecido con DatosExternos.enriquecer.

    En una vela sin datos externos no se entra, ni largo ni corto; las salidas se evalúan igual.
    """
    moneda = Moneda(
        symbol, df,
        entry_signal=lambda i, row: bool(strategy.should_buy(row())),
        exit_signal=lambda i, row, entry: bool(
            strategy.should_sell(row()) or strategy.should_close(row(), entry)),
    )
    if getattr(strategy, "allow_short", False):
        moneda.short_entry_signal = lambda i, row: bool(strategy.should_short(row()))
        moneda.short_exit_signal = lambda i, row, entry: bool(strategy.should_cover(row()))
    sin_dato = filas_sin_dato(strategy, df)
    if sin_dato is not None:
        moneda.velas_sin_externos = int(sin_dato.sum())
        moneda.entry_signal = _solo_con_datos(moneda.entry_signal, sin_dato)
        if moneda.short_entry_signal is not None:
            moneda.short_entry_signal = _solo_con_datos(moneda.short_entry_signal, sin_dato)
    return moneda


def registro_csv(carpeta_estrategia: str, timeframe: str) -> Callable[..., None]:
    """on_trade que escribe cada operación en el CSV de su moneda."""
    def on_trade(symbol: str, side: str, price: float, timestamp: int, pnl: float | None, cap: float | None) -> None:
        trade: dict[str, Any] = {"symbol": symbol, "side": side, "price": price, "timestamp": timestamp}
        if pnl is not None:
            trade.update(pnl=pnl, capital=cap)
        guardar_trade_a_csv(carpeta_estrategia, symbol, timeframe, trade)
    return on_trade


def run_backtest(
    strategy,
    df: pd.DataFrame,
    symbol: str,
    carpeta_estrategia: str | None = None,
    timeframe: str | None = None,
    escribir_trades: bool = False,
    fee_rate: float = DEFAULT_FEE_RATE,
    slippage: float = DEFAULT_SLIPPAGE,
    execution: str = "market",
    datos: DatosExternos | None = None,
) -> tuple[int, dict]:
    """
    Ejecuta la simulación de trading sobre datos históricos usando las señales
    de la estrategia (should_buy / should_sell) y su should_close (SL/TP).

    Llama internamente a strategy.populate_indicators(df), después de añadir las columnas de `datos` que
    pida la estrategia (EXTERNAL_DATA, que exige timeframe).
    Si escribir_trades=True escribe trades a CSV en streaming.
    fee_rate / slippage: coste por lado (fracción). Pasar 0 para un backtest sin costes. Se cobra la misma
    comisión a mercado que con orden límite, aunque algunos exchanges, como Bit2Me, cobren algo menos por una límite.
    execution: "market" o "limit" (ver _simulate).

    Es la cartera de una sola moneda.

    Devuelve: (trade_count, stats_dict)
    """
    if df is None or df.empty:
        return 0, _generate_empty_stats(symbol, strategy)

    df = (datos or DatosExternos()).enriquecer(strategy, df, symbol, timeframe)
    on_trade = None
    if escribir_trades and carpeta_estrategia and timeframe:
        on_trade = registro_csv(carpeta_estrategia, timeframe)
    cartera = _simulate(strategy, [moneda_clasica(strategy, symbol, df)], fee_rate, slippage, execution, on_trade)
    estado = cartera.estados[0]
    return estado.trade_count, cartera.stats(estado)


# =============================================================================
# MOTOR DE BACKTESTING CON PREDICCIONES ML
# =============================================================================

def moneda_con_predicciones(
    strategy, symbol: str, df: pd.DataFrame, predictions: np.ndarray, hold_on_neutral: bool = False,
) -> Moneda:
    """Moneda con las señales de un modelo (ver run_backtest_with_predictions).

    En una vela sin datos externos el modelo no da ninguna señal, tampoco de salida.
    """
    n_predictions = len(predictions)
    n_rows = len(df)
    if n_predictions != n_rows:
        logger.warning(
            "Longitud de predictions (%d) != filas de df (%d) para %s. "
            "Se recortará al mínimo.",
            n_predictions, n_rows, symbol,
        )
        min_len = min(n_predictions, n_rows)
        predictions = predictions[:min_len]
        df = df.iloc[:min_len].copy()

    preds = np.asarray(predictions).astype(int)
    # NEUTRAL (la banda neutra de una sigmoide) no entra ni cierra, como en engine_ai_rt.
    long_exit = (lambda i: preds[i] == -1) if hold_on_neutral else (lambda i: preds[i] not in (1, NEUTRAL))
    short_exit = (lambda i: preds[i] == 1) if hold_on_neutral else (lambda i: preds[i] != -1)
    sin_dato = filas_sin_dato(strategy, df)
    if sin_dato is not None:  # should_close sigue: es el stop y el objetivo de la estrategia, no una predicción
        long_exit = _solo_con_datos(long_exit, sin_dato)
        short_exit = _solo_con_datos(short_exit, sin_dato)
    moneda = Moneda(
        symbol, df,
        entry_signal=lambda i, row: preds[i] == 1,
        exit_signal=lambda i, row, entry: bool(long_exit(i) or strategy.should_close(row(), entry)),
    )
    if getattr(strategy, "allow_short", False):
        moneda.short_entry_signal = lambda i, row: preds[i] == -1
        moneda.short_exit_signal = lambda i, row, entry: bool(short_exit(i))
    if sin_dato is not None:
        moneda.velas_sin_externos = int(sin_dato.sum())
        moneda.entry_signal = _solo_con_datos(moneda.entry_signal, sin_dato)
        if moneda.short_entry_signal is not None:
            moneda.short_entry_signal = _solo_con_datos(moneda.short_entry_signal, sin_dato)
    return moneda


def run_backtest_with_predictions(
    strategy,
    df: pd.DataFrame,
    predictions: np.ndarray,
    symbol: str,
    fee_rate: float = DEFAULT_FEE_RATE,
    slippage: float = DEFAULT_SLIPPAGE,
    execution: str = "market",
    hold_on_neutral: bool = False,
    on_trade: Callable[[str, float, int, float | None, float | None], None] | None = None,
) -> dict[str, Any]:
    """
    Simula trades usando predicciones de un modelo ML sobre un DataFrame ya
    enriquecido con indicadores.

    A diferencia de run_backtest:
      - NO llama strategy.populate_indicators (df ya tiene los indicadores).
      - NO escribe trades a CSV.
      - Usa predictions[i] == 1 (etiqueta original) como señal de compra.
      - Cierra posición si predictions[i] no es 1 ni NEUTRAL, O si strategy.should_close() es True.
        Con hold_on_neutral (modelos de 3 clases) la predicción neutral no cierra: solo -1, como en el motor RT
        con IA (engine_ai_rt: BUY con 1, SELL con -1, sin acción con 0). Los cortos son el espejo.

    Parámetros
    ----------
    strategy : instancia de BaseStrategy (con capital y risk_per_trade).
    df       : DataFrame con columnas timestamp, close, y todos los indicadores.
               Debe estar ordenado por timestamp. NO debe llamarse populate_indicators
               sobre él antes de pasarlo aquí.
    predictions : array de etiquetas en el espacio original (−1, 0, 1),
                  con len(predictions) == len(df).
    symbol   : ticker (para el informe de stats).

    Devuelve
    --------
    dict con las mismas claves que run_backtest (incluye "sharpe").
    Si df está vacío devuelve _generate_empty_stats.
    """
    if df is None or df.empty:
        return _generate_empty_stats(symbol, strategy)

    moneda = moneda_con_predicciones(strategy, symbol, df, predictions, hold_on_neutral)
    # la de una sola moneda no lleva el símbolo en on_trade
    registrar = (lambda _symbol, *trade: on_trade(*trade)) if on_trade else None
    cartera = _simulate(strategy, [moneda], fee_rate, slippage, execution, registrar)
    return cartera.stats(cartera.estados[0])


# =============================================================================
# VARIAS MONEDAS CON UN SOLO CAPITAL
# =============================================================================

def run_portfolio(
    strategy,
    monedas: list[Moneda],
    fee_rate: float,
    slippage: float,
    execution: str = "market",
    on_trade: Callable[..., None] | None = None,
) -> dict[str, Any]:
    """
    Simula las monedas juntas, con un solo capital y los límites de riesgo del motor en vivo (ver _simulate).

    Cada df necesita timestamps únicos y crecientes, en ms.

    Devuelve {"stats": una entrada por moneda, "cartera": resultado conjunto, por año y frente a mantener}.
    La estadística de cada moneda es lo que ella ha aportado al capital inicial.
    """
    if not monedas:
        raise ValueError("run_portfolio necesita al menos una moneda con velas")
    cartera = _simulate(strategy, monedas, fee_rate, slippage, execution, on_trade, con_curva=True)
    informe = informe_cartera(
        [m.symbol for m in monedas],
        np.asarray(cartera.instantes, dtype=np.int64),
        np.asarray(cartera.curva, dtype=float),
        cartera.operaciones,
        [pd.Series(m.df["close"].to_numpy(dtype=float), index=m.df["timestamp"].to_numpy(dtype=np.int64))
         for m in monedas],
        cartera.inicial, fee_rate, slippage,
    )
    informe.update(rechazadas_riesgo=cartera.rechazadas_riesgo, rechazadas_capital=cartera.rechazadas_capital)
    return {"stats": [cartera.stats(m) for m in cartera.estados], "cartera": informe}


# =============================================================================
# CÁLCULO DE ESTADÍSTICAS (función interna, compartida)
# =============================================================================

def _calculate_backtest_stats(
    strategy,
    final_capital: float,
    capital_history: list[float],
    max_drawdown: float,
    df: pd.DataFrame,
    symbol: str,
    trade_count: int,
    op_ganadas: int,
    op_perdidas: int,
    pos_pnl: float,
    neg_pnl: float,
    equity: np.ndarray | None = None,
    timestamps: np.ndarray | None = None,
) -> dict[str, Any]:
    """Procesa las métricas de rendimiento usando los acumuladores calculados en caliente.

    Con la curva de equity por vela (equity) el drawdown incluye las pérdidas no realizadas
    y el Sharpe se anualiza; sin ella se usan los cierres de capital_history.
    """
    op_totales = max(trade_count // 2, 0)
    initial_capital = float(getattr(strategy, "capital", DEFAULT_CAPITAL))

    retorno_total = final_capital - initial_capital
    retorno_acumulado = (retorno_total / initial_capital * 100) if initial_capital > 0 else 0.0
    if equity is not None and len(equity) > 0:
        max_drawdown, max_drawdown_pct, abs_drawdown, sharpe = equity_metrics(
            equity, timestamps, initial_capital)
    else:
        abs_drawdown = max(0.0, initial_capital - min(capital_history)) if capital_history else 0.0
        peak = max(capital_history) if capital_history else 0.0
        max_drawdown_pct = (max_drawdown / peak * 100) if peak > 0 else 0.0
        sharpe = 0.0

    win_rate = (op_ganadas / op_totales * 100) if op_totales > 0 else 0.0
    if op_totales == 0:
        profit_factor = 0.0
    elif neg_pnl == 0:
        profit_factor = PROFIT_FACTOR_CAP if pos_pnl > 0 else 0.0
    else:
        profit_factor = min(pos_pnl / neg_pnl, PROFIT_FACTOR_CAP)

    fecha_inicio = "N/A"
    fecha_fin = "N/A"
    if not df.empty and "timestamp" in df.columns:
        fecha_inicio = datetime.fromtimestamp(
            df["timestamp"].iloc[0] / 1000, UTC
        ).isoformat()
        fecha_fin = datetime.fromtimestamp(
            df["timestamp"].iloc[-1] / 1000, UTC
        ).isoformat()

    resultado = RESULTADO_NEUTRO
    if retorno_total > 0:
        resultado = RESULTADO_GANANCIA
    elif retorno_total < 0:
        resultado = RESULTADO_PERDIDA

    return {
        "symbol": symbol,
        "timeframe": getattr(strategy, "timeframe", "N/A"),
        "op_ganadas": int(op_ganadas),
        "op_perdidas": int(op_perdidas),
        "op_totales": int(op_totales),
        # En dinero (unidad del capital); max_drawdown_pct es el mismo valor en % del pico.
        "max_drawdown": float(max_drawdown),
        "max_drawdown_pct": float(max_drawdown_pct),
        # Capital inicial menos el mínimo alcanzado (drawdown absoluto clásico).
        "abs_drawdown": float(abs_drawdown),
        "retorno_acumulado": float(retorno_acumulado),
        "retorno_total": float(retorno_total),
        "win_rate": float(win_rate),
        "profit_factor": float(profit_factor),
        "sharpe": round(float(sharpe), 6),
        "fecha_inicio": fecha_inicio,
        "fecha_fin": fecha_fin,
        "resultado": resultado,
    }


def _generate_empty_stats(symbol: str, strategy) -> dict[str, Any]:
    """Devuelve estadísticas vacías cuando no hay datos suficientes."""
    return {
        "symbol": symbol,
        "timeframe": getattr(strategy, "timeframe", "N/A"),
        "op_ganadas": 0,
        "op_perdidas": 0,
        "op_totales": 0,
        "max_drawdown": 0.0,
        "max_drawdown_pct": 0.0,
        "abs_drawdown": 0.0,
        "retorno_acumulado": 0.0,
        "retorno_total": 0.0,
        "win_rate": 0.0,
        "profit_factor": 0.0,
        "sharpe": 0.0,
        "fecha_inicio": "N/A",
        "fecha_fin": "N/A",
        "resultado": RESULTADO_NEUTRO,
        "velas_sin_externos": 0,
    }
