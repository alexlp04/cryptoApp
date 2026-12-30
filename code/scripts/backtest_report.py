"""backtest_report.py — Métricas de las curvas de un backtest: la de cada moneda, la de la cartera y comprar y mantener."""
from __future__ import annotations

from datetime import UTC, datetime
from typing import Any

import numpy as np
import pandas as pd

_MS_PER_YEAR: float = 365 * 24 * 3600 * 1000


def equity_metrics(
    equity: np.ndarray, timestamps: np.ndarray | None, initial_capital: float,
) -> tuple[float, float, float, float]:
    """(max_drawdown en dinero, max_drawdown en %, abs_drawdown, sharpe anualizado) de la curva por vela."""
    if len(equity) == 0:
        return 0.0, 0.0, 0.0, 0.0
    peak = np.maximum.accumulate(equity)
    drawdown = peak - equity
    with np.errstate(divide="ignore", invalid="ignore"):
        dd_pct = np.where(peak > 0, drawdown / peak, 0.0)
    abs_drawdown = max(0.0, initial_capital - float(equity.min()))

    sharpe = 0.0
    if len(equity) > 2:
        prev = equity[:-1]
        returns = np.diff(equity) / np.where(prev != 0, prev, 1.0)
        std = float(returns.std(ddof=1))
        if std > 1e-12:
            periods_per_year = 1.0
            if timestamps is not None and len(timestamps) > 1:
                step = float(np.median(np.diff(timestamps.astype(float))))
                if step > 0:
                    periods_per_year = _MS_PER_YEAR / step
            sharpe = float(returns.mean() / std * np.sqrt(periods_per_year))
    return float(drawdown.max()), float(dd_pct.max() * 100), abs_drawdown, sharpe


def _ganancia_pct(final: float, base: float) -> float:
    return float((final / base - 1) * 100) if base > 0 else 0.0


def _caida_pct(base: float, curva: np.ndarray) -> float:
    """Peor caída desde el máximo, en %, contando el punto de partida."""
    return equity_metrics(np.concatenate(([base], curva)), None, base)[1]


def _resumen(curva: np.ndarray, instantes: np.ndarray, inicial: float) -> dict[str, Any]:
    final = float(curva[-1])
    # Cada marca es el inicio de su vela: la última también dura (el paso habitual, como en equity_metrics).
    paso = float(np.median(np.diff(instantes))) if len(instantes) > 1 else 0.0
    duracion = float(instantes[-1] - instantes[0]) + paso
    anual = None
    if duracion >= _MS_PER_YEAR and inicial > 0:
        anual = float((max(final / inicial, 0.0) ** (_MS_PER_YEAR / duracion) - 1) * 100)
    return {
        "ganancia_pct": _ganancia_pct(final, inicial),
        "anual_pct": anual,
        "sharpe": round(equity_metrics(curva, instantes, inicial)[3], 6),
        "peor_caida_pct": _caida_pct(inicial, curva),
    }


def _comprar_y_mantener(
    cierres: list[pd.Series], instantes: np.ndarray, inicial: float, fee_rate: float, slippage: float,
) -> np.ndarray:
    """Curva de repartir el capital a partes iguales y no tocarlo: compra en la primera vela de cada moneda y vende
    en la última, con los mismos costes que una operación."""
    parte = inicial / len(cierres)
    curvas = []
    for cierre in cierres:  # cierres: precio de cierre de cada moneda, indexado por timestamp
        unidades = parte / (cierre.iloc[0] * (1 + slippage) * (1 + fee_rate))
        valor = unidades * cierre * (1 - slippage)
        valor.iloc[-1] *= 1 - fee_rate
        # antes de su primera vela es dinero quieto; después de la última, lo que se cobró
        curvas.append(valor.reindex(instantes).ffill().fillna(parte).to_numpy())
    return np.sum(curvas, axis=0)


def informe_cartera(
    simbolos: list[str],
    instantes: np.ndarray,
    curva: np.ndarray,
    operaciones: list[tuple[int, float]],
    cierres: list[pd.Series],
    inicial: float,
    fee_rate: float,
    slippage: float,
) -> dict[str, Any]:
    """Resultado de la cartera, por año natural (UTC) y frente a comprar y mantener.

    instantes y curva: un punto por instante simulado. operaciones: (timestamp de cierre, comisiones pagadas).
    """
    mantener = _comprar_y_mantener(cierres, instantes, inicial, fee_rate, slippage)
    anios_curva = pd.to_datetime(instantes, unit="ms", utc=True).year.to_numpy()
    anios_cierre = pd.to_datetime([ts for ts, _ in operaciones], unit="ms", utc=True).year.to_numpy()

    anios = []
    for anio in np.unique(anios_curva):
        indices = np.flatnonzero(anios_curva == anio)
        desde, hasta = indices[0], indices[-1] + 1
        # La ganancia del año va del último punto del anterior (o del capital inicial) al último de este.
        base = float(curva[desde - 1]) if desde else inicial
        base_mantener = float(mantener[desde - 1]) if desde else inicial
        anios.append({
            "anio": int(anio),
            "ganancia_pct": _ganancia_pct(curva[hasta - 1], base),
            "peor_caida_pct": _caida_pct(base, curva[desde:hasta]),
            "operaciones": int(np.sum(anios_cierre == anio)),
            "mantener_pct": _ganancia_pct(mantener[hasta - 1], base_mantener),
            "mantener_caida_pct": _caida_pct(base_mantener, mantener[desde:hasta]),
        })

    return {
        "simbolos": simbolos,
        "fecha_inicio": datetime.fromtimestamp(instantes[0] / 1000, UTC).isoformat(),
        "fecha_fin": datetime.fromtimestamp(instantes[-1] / 1000, UTC).isoformat(),
        "comision": fee_rate,
        "capital_inicial": inicial,
        "capital_final": float(curva[-1]),
        **_resumen(curva, instantes, inicial),
        "operaciones": len(operaciones),
        "comisiones": float(sum(fee for _, fee in operaciones)),
        "mantener": _resumen(mantener, instantes, inicial),
        "anios": anios,
    }
