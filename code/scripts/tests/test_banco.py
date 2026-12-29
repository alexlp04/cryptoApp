"""Tests del banco de pruebas: las cuentas de `simular` van hechas a mano."""
from __future__ import annotations

import csv
import shutil
import sys
import types
from datetime import UTC, datetime, timedelta

import banco
import numpy as np
import pandas as pd
import pytest

NAN = float("nan")


def _indice(n: int, inicio: str = "2019-01-01 12:00") -> pd.DatetimeIndex:
    return pd.date_range(inicio, periods=n, freq="12h", tz="UTC")


def _panel(cierres: dict[str, list[float]], **otros: dict[str, list[float]]) -> banco.Panel:
    """Panel a mano: por defecto apertura, máximo y mínimo son el cierre."""
    indice = _indice(len(next(iter(cierres.values()))))
    close = pd.DataFrame(cierres, index=indice, dtype=float)
    tablas = {campo: close.copy() for campo in ("open", "high", "low", "volume")}
    for campo, valores in otros.items():
        tablas[campo] = pd.DataFrame(valores, index=indice, dtype=float)
    return banco.Panel(close=close, funding=close * NAN, externos=pd.DataFrame(index=indice), **tablas)


def _pesos(panel: banco.Panel, **columnas: list[float]) -> pd.DataFrame:
    return pd.DataFrame(columnas, index=panel.close.index, dtype=float)


def _panel_azar(monedas: int = 3, velas: int = 3000, inicio: str = "2018-01-01 12:00") -> banco.Panel:
    """Paseo aleatorio con semilla fija."""
    azar = np.random.default_rng(7)
    indice = _indice(velas, inicio)
    nombres = [f"M{i}" for i in range(monedas)]
    close = pd.DataFrame(100 * np.exp(azar.normal(0, 0.02, (velas, monedas)).cumsum(axis=0)),
                         index=indice, columns=nombres)
    abre = close.shift(1).fillna(close)
    return banco.Panel(open=abre, high=np.maximum(abre, close) * 1.005, low=np.minimum(abre, close) * 0.995,
                       close=close, volume=close * 0 + 1, funding=close * NAN, externos=pd.DataFrame(index=indice))


# ── simular ──────────────────────────────────────────────────────────────────

def test_una_subida_del_10_con_su_coste():
    panel = _panel({"A": [100, 110, 121]})

    resultado = banco.simular(panel, _pesos(panel, A=[1, 0, 0]), None, coste=0.003)

    # vela 1: +10 % menos el coste de entrar; vela 2: solo el coste de salir
    assert resultado.retornos.tolist() == pytest.approx([0, 0.097, -0.003])
    assert resultado.operaciones == 1


def test_el_peso_no_gana_en_la_misma_vela_en_que_se_decide():
    panel = _panel({"A": [100, 200, 200]})

    resultado = banco.simular(panel, _pesos(panel, A=[0, 1, 1]), None, coste=0)

    assert resultado.retornos.tolist() == pytest.approx([0, 0, 0])


def test_stop_tocado_sale_al_precio_del_stop():
    panel = _panel({"A": [100, 95, 95]}, open={"A": [100, 99, 95]}, low={"A": [100, 80, 95]})
    stops = _pesos(panel, A=[90, NAN, NAN])

    resultado = banco.simular(panel, _pesos(panel, A=[1, 1, 1]), stops, coste=0.003)

    assert resultado.retornos.tolist() == pytest.approx([0, -0.1 - 0.003 - 0.003, 0])


def test_apertura_por_debajo_del_stop_sale_a_la_apertura():
    panel = _panel({"A": [100, 85]}, open={"A": [100, 80]}, low={"A": [100, 75]})

    resultado = banco.simular(panel, _pesos(panel, A=[1, 1]), _pesos(panel, A=[90, 90]), coste=0)

    assert resultado.retornos.tolist() == pytest.approx([0, -0.2])


def test_el_stop_no_se_mueve_despues_de_entrar():
    panel = _panel({"A": [100, 100, 100]}, low={"A": [100, 100, 94]})
    stops = _pesos(panel, A=[90, 95, 95])

    resultado = banco.simular(panel, _pesos(panel, A=[1, 1, 1]), stops, coste=0)

    assert resultado.retornos.tolist() == pytest.approx([0, 0, 0])


def test_no_reentra_hasta_que_el_peso_haya_sido_cero():
    panel = _panel({"A": [100, 100, 110, 121, 121, 133.1]}, low={"A": [100, 80, 110, 121, 121, 133.1]})
    stops = _pesos(panel, A=[90, 90, 90, 90, 90, 90])

    # el stop salta en la vela 1; el peso sigue a 1 (bloqueado) hasta el 0 de la vela 3, y en la 4 vuelve a entrar
    resultado = banco.simular(panel, _pesos(panel, A=[1, 1, 1, 0, 1, 1]), stops, coste=0)

    assert resultado.retornos.tolist() == pytest.approx([0, -0.1, 0, 0, 0, 0.1])
    assert resultado.operaciones == 2


def test_el_cero_de_la_vela_del_stop_ya_desbloquea():
    panel = _panel({"A": [100, 100, 100, 110]}, low={"A": [100, 80, 100, 110]})
    stops = _pesos(panel, A=[90, 90, 90, 90])

    resultado = banco.simular(panel, _pesos(panel, A=[1, 0, 1, 1]), stops, coste=0)

    assert resultado.retornos.tolist() == pytest.approx([0, -0.1, 0, 0.1])


def test_tres_monedas_con_peso_1_se_recortan_a_un_tercio():
    panel = _panel({"A": [100, 130], "B": [100, 100], "C": [100, 100]})

    resultado = banco.simular(panel, _pesos(panel, A=[1, 1], B=[1, 1], C=[1, 1]), None, coste=0.003)

    assert resultado.retornos.tolist() == pytest.approx([0, 0.1 - 0.003])
    assert resultado.operaciones == 3


def test_una_moneda_que_empieza_a_cotizar_a_mitad():
    panel = _panel({"A": [100, 100, 100, 100], "B": [NAN, NAN, 50, 55]})

    resultado = banco.simular(panel, _pesos(panel, A=[0, 0, 0, 0], B=[1, 1, 1, 1]), None, coste=0)

    assert resultado.retornos.tolist() == pytest.approx([0, 0, 0, 0.1])
    assert resultado.entradas.tolist() == [0, 0, 0, 1]


@pytest.mark.parametrize("peso", [-0.1, 1.5])
def test_un_peso_fuera_de_0_a_1_es_un_error(peso):
    panel = _panel({"A": [100, 110]})

    with pytest.raises(ValueError, match="entre 0 y 1"):
        banco.simular(panel, _pesos(panel, A=[peso, 0]), None, coste=0)


# ── mirar el futuro ──────────────────────────────────────────────────────────

class _Adivina:
    def posiciones(self, panel):
        return (panel.close.shift(-1) > panel.close).astype(float) / 3


class _MediaCentrada:
    def posiciones(self, panel):
        return (panel.close > panel.close.rolling(21, center=True).mean()).astype(float) / 3


@pytest.mark.parametrize("idea", [_Adivina(), _MediaCentrada()])
def test_una_idea_que_mira_el_futuro_se_detecta(idea):
    assert banco.mira_el_futuro(idea, _panel_azar(velas=600)) is not None


class _AdivinaLosLunes:
    """Solo decide una vez por semana: cortar al azar casi nunca cae en la vela en la que mira."""

    def posiciones(self, panel):
        sube = (panel.close.shift(-1) > panel.close).astype(float) / 3
        lunes = (panel.close.index.dayofweek == 0) & (panel.close.index.hour == 0)
        return sube[lunes].reindex(panel.close.index).ffill().fillna(0)


def test_una_idea_semanal_que_mira_una_vela_adelante_se_detecta():
    assert banco.mira_el_futuro(_AdivinaLosLunes(), _panel_azar(velas=1400), cortes=5) is not None


def test_la_ruptura_no_mira_el_futuro():
    ruptura = banco.cargar_idea(banco.IDEAS / "ruptura.py")

    assert banco.mira_el_futuro(ruptura, _panel_azar(velas=600)) is None


@pytest.mark.parametrize("nombre", ["mantener", "impulso"])
def test_las_otras_ideas_tampoco(nombre):
    assert banco.mira_el_futuro(banco.cargar_idea(banco.IDEAS / f"{nombre}.py"), _panel_azar(velas=600)) is None


# ── las ideas incluidas ──────────────────────────────────────────────────────

def test_la_ruptura_entra_sobre_el_maximo_de_40_velas_y_sale_bajo_el_minimo_de_20():
    cierres = [100.0] * 45 + [110.0] * 5 + [90.0] + [95.0] * 3
    panel = _panel({"A": cierres}, high={"A": [c + 1 for c in cierres]}, low={"A": [c - 1 for c in cierres]})
    ruptura = banco.cargar_idea(banco.IDEAS / "ruptura.py")

    pesos = ruptura.posiciones(panel)["A"]
    stops = ruptura.stops(panel)["A"]

    assert pesos.iloc[:45].eq(0).all()
    assert pesos.iloc[45:50].eq(1).all()      # una sola moneda: 1/1
    assert pesos.iloc[50:].eq(0).all()
    atr = (27 * 2 + 11) / 28 * 2 ** 0.5       # 27 rangos de 2 y el de la vela que rompe (111 - 100)
    assert stops.iloc[45:50].tolist() == pytest.approx([110 - 3 * atr] * 5)


def test_la_ruptura_da_un_treintavo_por_moneda():
    panel = _panel({f"M{i}": [100.0] * 45 + [110.0] for i in range(30)})

    pesos = banco.cargar_idea(banco.IDEAS / "ruptura.py").posiciones(panel)

    assert pesos.iloc[-1].tolist() == pytest.approx([1 / 30] * 30)


def test_impulso_elige_el_lunes_las_cinco_que_mas_suben():
    subidas = {f"M{i}": list(100 * (1 + i / 1000) ** np.arange(200)) for i in range(7)}
    panel = _panel(subidas)
    pesos = banco.cargar_idea(banco.IDEAS / "impulso.py").posiciones(panel)

    assert pesos.iloc[:60].sum().sum() == 0   # sin 60 velas de historia no hay ranking
    assert pesos.iloc[-1].tolist() == pytest.approx([0, 0, 0.2, 0.2, 0.2, 0.2, 0.2])
    primera = pesos.index[pesos.sum(axis=1) > 0][0]
    assert (primera.day_name(), primera.hour) == ("Monday", 0)


# ── veredicto ────────────────────────────────────────────────────────────────

def _serie(por_anio: list[float], azar_sd: float = 0.0) -> pd.Series:
    """Cuatro años (2021-2024) de retornos por vela, con la media pedida cada año."""
    indice = pd.date_range("2021-01-01", "2024-12-31 12:00", freq="12h", tz="UTC")
    valores = np.random.default_rng(3).normal(0, azar_sd, len(indice)) if azar_sd else np.zeros(len(indice))
    for anio, media in zip(range(2021, 2025), por_anio, strict=True):
        valores[indice.year == anio] += media
    return pd.Series(valores, index=indice)


def test_una_idea_al_azar_no_pasa():
    ruptura = _serie([0, 0, 0, 0])
    azar = pd.Series(np.random.default_rng(11).normal(0, 0.01, len(ruptura)), index=ruptura.index)

    assert not banco.veredicto(azar, ruptura).pasa


def test_la_ruptura_mas_una_ventaja_pasa():
    ruptura = _serie([0, 0, 0, 0], azar_sd=0.01)

    resultado = banco.veredicto(ruptura + 0.001, ruptura)

    assert resultado.pasa
    assert resultado.anios_ganados == 4
    assert resultado.diferencia_anual == pytest.approx(0.73)
    assert resultado.intervalo == pytest.approx((0.73, 0.73))


def test_ganar_dos_de_cuatro_anios_no_pasa_aunque_la_media_sea_alta():
    resultado = banco.veredicto(_serie([0.003, 0.003, -0.0001, -0.0001]), _serie([0, 0, 0, 0]))

    assert resultado.anios_ganados == 2
    assert resultado.diferencia_anual > 1
    assert not resultado.pasa


def test_el_veredicto_no_cambia_entre_ejecuciones():
    idea, ruptura = _serie([0.001] * 4, azar_sd=0.01), _serie([0, 0, 0, 0])

    primero = banco.veredicto(idea, ruptura)
    segundo = banco.veredicto(idea, ruptura)

    assert primero == segundo


# ── recorrido por años ───────────────────────────────────────────────────────

class _Espia:
    def __init__(self):
        self.entrenos: list[pd.Timestamp] = []
        self.pedidos: list[pd.Timestamp] = []

    def entrenar(self, pasado):
        self.entrenos.append(pasado.close.index[-1])

    def posiciones(self, panel):
        self.pedidos.append(panel.close.index[-1])
        # el peso dice de qué año de prueba es la petición
        return panel.close * 0 + (panel.close.index[-1].year - 2000) / 100


def test_cada_anio_se_entrena_solo_con_lo_anterior_y_usa_solo_sus_posiciones(monkeypatch):
    panel = _panel_azar(monedas=1, velas=1400, inicio="2020-06-01 12:00")
    usadas = []
    original = banco.simular
    monkeypatch.setattr(banco, "simular", lambda p, pos, st, c: usadas.append(pos) or original(p, pos, st, c))
    idea = _Espia()

    resultado = banco.recorrer(idea, panel, [2021, 2022], coste=0, vigilar=False)

    assert idea.entrenos == [pd.Timestamp("2020-12-25", tz="UTC"), pd.Timestamp("2021-12-25", tz="UTC")]
    assert idea.pedidos == [pd.Timestamp("2021-12-31 12:00", tz="UTC"), pd.Timestamp("2022-05-02", tz="UTC")]
    pesos = usadas[0]["M0"]
    assert pesos[pesos.index.year == 2021].eq(0.21).all()
    assert pesos[pesos.index.year == 2022].eq(0.22).all()
    assert resultado.retornos.index[0] == pd.Timestamp("2021-01-01", tz="UTC")
    assert set(resultado.retornos.index.year) == {2021, 2022}
    assert resultado.operaciones == 1  # la posición abierta antes de 2021 cuenta una vez y sigue al cambiar de año


def test_la_vigilancia_corre_en_cada_anio_de_prueba():
    with pytest.raises(banco.IdeaRechazada, match="futuro"):
        banco.recorrer(_Adivina(), _panel_azar(velas=1600), [2019], coste=0, vigilar=True)


def test_un_anio_sin_velas_es_un_error():
    with pytest.raises(ValueError, match="2024"):
        banco.recorrer(_Espia(), _panel_azar(velas=100), [2024], coste=0, vigilar=False)


# ── datos ────────────────────────────────────────────────────────────────────

class _Valor:
    def __init__(self, nombre, moneda, fecha, valor):
        self.nombre, self.moneda, self.fecha, self.valor = nombre, moneda, fecha, valor


def _fuentes_falsas(monkeypatch, valores, errores=None):
    """external_data de mentira: lo escribe otra tarea y aquí no se sale a Internet."""
    falso = types.ModuleType("external_data")
    falso.MONEDAS = ("BTC", "ETH")
    falso.RETRASO_DIAS = dict.fromkeys(("miedo_codicia", "vix", "funding"), 1) | {"funding": 0}
    falso.descargas = []
    falso.disponible_desde = lambda nombre, fecha: (
        datetime(fecha.year, fecha.month, fecha.day, tzinfo=UTC)
        + timedelta(days=1 + falso.RETRASO_DIAS[nombre]))

    def descargar(desde, hasta):
        falso.descargas.append((desde, hasta))
        return valores, errores or {}

    falso.descargar_series = descargar
    monkeypatch.setitem(sys.modules, "external_data", falso)
    return falso


def _velas_en_disco(carpeta):
    """Caché de velas con filas de 2024 y 2025."""
    aperturas = pd.date_range("2024-12-28", "2025-01-03", freq="12h", tz="UTC")
    for moneda in ("BTC", "ETH"):
        filas = pd.DataFrame({"t": [int(a.timestamp() * 1000) for a in aperturas], "open": 1.0, "high": 1.0,
                              "low": 1.0, "close": 1.0, "volume": 1.0})
        filas.to_csv(carpeta / f"{moneda}USDT-12h.csv.gz", index=False)


def test_un_dato_externo_no_aparece_antes_de_conocerse(monkeypatch, tmp_path):
    dia = datetime(2024, 12, 29, tzinfo=UTC).date()
    _fuentes_falsas(monkeypatch, [_Valor("miedo_codicia", "", dia, 50.0), _Valor("funding", "ETH", dia, 0.01)])
    _velas_en_disco(tmp_path)

    panel = banco.cargar_panel(2024, tmp_path)

    # retraso 1: desde el 31; funding (retraso 0): desde el 30
    miedo = panel.externos["miedo_codicia"].dropna()
    assert miedo.index[0] == pd.Timestamp("2024-12-31", tz="UTC")
    funding = panel.funding["ETH"].dropna()
    assert funding.index[0] == pd.Timestamp("2024-12-30", tz="UTC")
    assert panel.funding["BTC"].isna().all()
    assert panel.externos["vix"].isna().all()


def test_un_dato_viejo_deja_de_valer(monkeypatch, tmp_path):
    dia = datetime(2024, 12, 1, tzinfo=UTC).date()
    _fuentes_falsas(monkeypatch, [_Valor("miedo_codicia", "", dia, 50.0)])
    _velas_en_disco(tmp_path)

    assert banco.cargar_panel(2024, tmp_path).externos["miedo_codicia"].isna().all()


def test_ninguna_vela_llega_a_2025(monkeypatch, tmp_path):
    _fuentes_falsas(monkeypatch, [])
    _velas_en_disco(tmp_path)

    panel = banco.cargar_panel(2024, tmp_path)

    assert panel.close.index[-1] == pd.Timestamp("2024-12-31 12:00", tz="UTC")
    assert panel.close.index[0] == pd.Timestamp("2024-12-28 12:00", tz="UTC")  # índice = cierre


def test_pedir_anios_posteriores_a_2024_es_un_error(tmp_path):
    with pytest.raises(ValueError, match="2024"):
        banco.cargar_panel(2025, tmp_path)


def test_los_datos_externos_se_guardan_y_no_se_vuelven_a_bajar(monkeypatch, tmp_path):
    dia = datetime(2024, 12, 29, tzinfo=UTC).date()
    falso = _fuentes_falsas(monkeypatch, [_Valor("miedo_codicia", "", dia, 50.0)])
    _velas_en_disco(tmp_path)

    primero = banco.cargar_panel(2024, tmp_path)
    segundo = banco.cargar_panel(2024, tmp_path)

    assert len(falso.descargas) == 1
    pd.testing.assert_frame_equal(primero.externos, segundo.externos)


def test_con_una_fuente_caida_no_se_guarda_la_copia(monkeypatch, tmp_path, capsys):
    falso = _fuentes_falsas(monkeypatch, [], errores={"fred": "HTTP 500"})
    _velas_en_disco(tmp_path)

    banco.cargar_panel(2024, tmp_path)
    banco.cargar_panel(2024, tmp_path)

    assert len(falso.descargas) == 2
    assert "fred" in capsys.readouterr().err


def test_las_velas_se_bajan_por_paginas_y_sin_pasar_de_2024(monkeypatch, tmp_path):
    fin = int(datetime(2025, 1, 1, tzinfo=UTC).timestamp() * 1000)
    ms = 43_200_000
    filas = [[fin - ms * i, "1", "2", "0.5", "1.5", "10"] for i in range(1500, 0, -1)]
    pedidas = []

    def pagina(params):
        pedidas.append(params)
        return [f for f in filas if params["startTime"] <= f[0] <= params["endTime"]][:1000]

    monkeypatch.setattr(banco, "_klines_page", pagina)

    velas = banco.cargar_velas("BTC", tmp_path)
    otra_vez = banco.cargar_velas("BTC", tmp_path)

    assert len(pedidas) == 2
    assert pedidas[0]["symbol"] == "BTCUSDT"
    assert pedidas[0]["endTime"] == fin - 1
    assert len(velas) == len(otra_vez) == 1500
    assert velas["close"].iloc[0] == 1.5


def test_una_moneda_sin_velas_es_un_error_y_no_deja_copia(monkeypatch, tmp_path):
    monkeypatch.setattr(banco, "_klines_page", lambda params: [])

    with pytest.raises(ValueError, match="BTC"):
        banco.cargar_velas("BTC", tmp_path)

    assert list(tmp_path.iterdir()) == []


# ── registro e informe ───────────────────────────────────────────────────────

IDEA_PLANA = """
# {nombre}
class Idea:
    def posiciones(self, panel):
        return panel.close * 0
"""
IDEA_TRAMPOSA = """
class Idea:
    def posiciones(self, panel):
        return (panel.close.shift(-1) > panel.close).astype(float) / 3
"""
IDEA_ROTA = """
class Idea:
    def posiciones(self, panel):
        raise RuntimeError("rota")
"""


@pytest.fixture
def banco_de_mentira(monkeypatch, tmp_path):
    for referencia in ("ruptura", "mantener"):
        shutil.copy(banco.IDEAS / f"{referencia}.py", tmp_path)
    monkeypatch.setattr(banco, "IDEAS", tmp_path)
    monkeypatch.setattr(banco, "REGISTRO", tmp_path / "experimentos.csv")
    monkeypatch.setattr(banco, "cargar_panel", lambda hasta: _panel_azar(velas=2600))

    def ejecutar(nombre: str, codigo: str) -> int:
        fichero = tmp_path / f"{nombre}.py"
        fichero.write_text(codigo, encoding="utf-8")
        return banco.main([str(fichero), "--desde", "2019", "--hasta", "2020"])

    def lineas() -> list[dict]:
        with open(tmp_path / "experimentos.csv", newline="", encoding="utf-8") as f:
            return list(csv.DictReader(f))

    return ejecutar, lineas


def test_cada_prueba_deja_su_linea_y_cuenta_ideas_distintas(banco_de_mentira, capsys):
    ejecutar, lineas = banco_de_mentira

    assert ejecutar("a", IDEA_PLANA.format(nombre="a")) == 0
    assert ejecutar("a", IDEA_PLANA.format(nombre="a")) == 0
    assert ejecutar("b", IDEA_PLANA.format(nombre="b")) == 0

    registro = lineas()
    assert [fila["idea"] for fila in registro] == ["a", "a", "b"]
    assert registro[0]["huella"] == registro[1]["huella"] != registro[2]["huella"]
    assert registro[0]["resultado"].startswith("NO PASA")
    salida = capsys.readouterr().out
    assert "Ideas distintas probadas: 2" in salida
    assert "Con 50 €" in salida


def test_una_idea_rechazada_tambien_se_registra_y_no_enseña_resultados(banco_de_mentira, capsys):
    ejecutar, lineas = banco_de_mentira

    assert ejecutar("t", IDEA_TRAMPOSA) == 1

    assert lineas()[0]["resultado"].startswith("RECHAZADA")
    salida = capsys.readouterr().out
    assert "RECHAZADA" in salida
    assert "Sharpe" not in salida


@pytest.mark.usefixtures("banco_de_mentira")
def test_una_idea_de_otra_carpeta_no_se_ejecuta(tmp_path_factory, capsys):
    ajena = tmp_path_factory.mktemp("otra") / "ajena.py"
    ajena.write_text(IDEA_ROTA, encoding="utf-8")

    with pytest.raises(SystemExit):
        banco.main([str(ajena)])

    assert "code/ideas" in capsys.readouterr().err
    assert not banco.REGISTRO.exists()


def test_una_idea_que_falla_tambien_se_registra(banco_de_mentira):
    ejecutar, lineas = banco_de_mentira

    with pytest.raises(RuntimeError):
        ejecutar("r", IDEA_ROTA)

    assert "RuntimeError: rota" in lineas()[0]["resultado"]
