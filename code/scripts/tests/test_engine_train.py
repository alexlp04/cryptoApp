"""Tests del entrypoint de entrenamiento (engine_train.main) sobre un dataset sintético."""
from __future__ import annotations

import json
import re

import engine_train
import joblib
import numpy as np
import pandas as pd
import pytest
import shared_utils
from externos_de_prueba import EstrategiaConMiedo, miedo_desde


def _dataset(n: int = 700) -> list[dict]:
    rng = np.random.default_rng(7)
    close = 40_000.0 * np.exp(np.cumsum(rng.normal(0, 0.004, n)))
    return pd.DataFrame({
        "timestamp": 1_700_000_000_000 + np.arange(n) * 3_600_000,
        "open": close * 0.999, "high": close * 1.004, "low": close * 0.996,
        "close": close, "volume": rng.uniform(100, 500, n),
    }).to_dict("records")


def _payload(**override) -> dict:
    return {"model_type": "random_forest", "symbol": "BTCUSDT", "timeframe": "1h",
            "strategy_name": "StressTestStrategy", "warmup_candles": 30, "dataset": _dataset(),
            "hyperparameters": {"n_estimators": 10, "max_depth": 3}, **override}


@pytest.fixture
def entrenar(tmp_path, monkeypatch):
    """Ejecuta main() con un payload dado en una carpeta de proyecto temporal y devuelve (respuesta, error)."""
    monkeypatch.setattr(engine_train, "PROJECT_ROOT", str(tmp_path))
    monkeypatch.setattr(shared_utils, "PROJECT_ROOT", str(tmp_path))
    salida: dict = {}

    def run(payload: dict):
        monkeypatch.setattr(engine_train, "read_request_payload", lambda: payload)
        monkeypatch.setattr(engine_train, "write_response", lambda tipo, body: salida.update(tipo=tipo, body=body))
        monkeypatch.setattr(engine_train, "write_error", lambda code, msg: salida.update(error=msg))
        try:
            engine_train.main()
        except SystemExit as exc:
            salida["exit"] = exc.code
        return salida

    return run


def _referencia(monkeypatch, valor: float) -> None:
    """Fija el F1 a superar: con datos al azar, que un modelo lo supere o no sería cuestión de suerte."""
    monkeypatch.setattr(engine_train, "baseline_f1", lambda *a: valor)


def _ficheros(carpeta) -> dict[str, bytes]:
    return {f.name: f.read_bytes() for f in carpeta.iterdir()}


_MODELOS = [("random_forest", {"n_estimators": 10, "max_depth": 3}),
            ("neural_network", {"epochs": 1, "layers": [8]})]


@pytest.mark.parametrize(("model_type", "hyperparameters"), _MODELOS)
def test_un_modelo_que_no_supera_la_referencia_no_toca_el_anterior(
        entrenar, monkeypatch, tmp_path, model_type, hyperparameters):
    _referencia(monkeypatch, 0.0)
    primero = entrenar(_payload(model_type=model_type, hyperparameters=hyperparameters))["body"]
    assert primero["model_saved_at"] and "not_saved_reason" not in primero
    antes = _ficheros(tmp_path / "models")
    assert {primero["model_saved_at"], primero["model_saved_at"].rsplit(".", 1)[0] + ".metadata.json"} <= antes.keys()

    _referencia(monkeypatch, 1.0)
    body = entrenar(_payload(model_type=model_type, hyperparameters=hyperparameters, warmup_candles=40))["body"]

    assert body["status"] == "success" and body["model_saved_at"] is None
    assert re.fullmatch(r"F1 0,\d{3} no supera la referencia sin modelo \(1,000\)", body["not_saved_reason"])
    assert _ficheros(tmp_path / "models") == antes


def test_sin_modelo_anterior_un_modelo_malo_no_crea_nada(entrenar, monkeypatch, tmp_path):
    _referencia(monkeypatch, 1.0)

    assert entrenar(_payload())["body"]["model_saved_at"] is None
    assert not list((tmp_path / "models").iterdir())


def test_entrena_guarda_modelo_firmado_y_describe_su_procedencia(entrenar, monkeypatch, tmp_path):
    _referencia(monkeypatch, 0.0)
    salida = entrenar(_payload())

    assert salida["tipo"] == "TRAIN_RESPONSE" and salida["body"]["status"] == "success"
    modelo = tmp_path / "models" / "random_forest_1h_BTCUSDT_StressTestStrategy.pkl"
    assert modelo.exists()
    assert modelo.with_suffix(".manifest.json").exists()
    meta = json.loads(modelo.with_suffix(".metadata.json").read_text())
    assert meta["provenance"]["symbol"] == "BTCUSDT"
    assert meta["provenance"]["train_rows"] == salida["body"]["data_info"]["velas_entrenamiento"]
    assert {"trained_at", "git_sha", "data_from_ts", "data_to_ts", "metrics"} <= meta["provenance"].keys()


def test_el_pkl_dice_para_que_moneda_y_temporalidad_se_entreno(entrenar, monkeypatch, tmp_path):
    _referencia(monkeypatch, 0.0)
    salida = entrenar(_payload())["body"]

    modelo = joblib.load(tmp_path / "models" / salida["model_saved_at"])
    assert (modelo.trained_symbol, modelo.trained_timeframe) == ("BTCUSDT", "1h")


def test_la_simulacion_de_test_recibe_las_senales_del_motor_en_vivo(entrenar, monkeypatch):
    """La simulación que se enseña sigue la misma regla que el motor en vivo (#194)."""
    original = engine_train.run_backtest_with_predictions
    marcas, simuladas = [], []

    def senales(model, model_type, x, label_classes):
        marcas.append((model_type, label_classes))
        return np.full(len(x), 7), None

    def espia(strategy, df, predicciones, *args, **kwargs):
        simuladas.append(set(predicciones.tolist()))
        return original(strategy, df, predicciones, *args, **kwargs)

    monkeypatch.setattr(engine_train, "senales_del_modelo", senales)
    monkeypatch.setattr(engine_train, "run_backtest_with_predictions", espia)

    entrenar(_payload())

    assert marcas == [("ml_standard", [-1, 0, 1])]
    assert simuladas == [{7}]


def test_la_ultima_fila_de_train_se_descarta_para_no_tocar_el_test(entrenar):
    body = entrenar(_payload())["body"]
    info = body["data_info"]

    # 80 % de las filas utilizables menos la última de train (su etiqueta mira la primera de test)
    assert info["velas_entrenamiento"] == int(info["total_velas_usadas"] * 0.8) - 1
    assert info["velas_entrenamiento"] + info["velas_prueba"] <= info["total_velas_usadas"] - 1


def test_con_tres_clases_las_metricas_son_la_media_por_clase_e_incluyen_train_y_baseline(entrenar):
    claves = list(entrenar(_payload())["body"]["metrics"])

    assert any("media por clase" in k for k in claves if k.startswith("Precision"))
    assert any("train" in k for k in claves) and any("baseline" in k for k in claves)


@pytest.mark.parametrize(("cambio", "mensaje"), [
    ({"warmup_candles": None}, "warmup_candles es obligatorio"),
    ({"dataset": []}, "dataset esta vacio"),
    ({"strategy_name": None}, "strategy_name es obligatorio"),
    ({"symbol": "../etc"}, "símbolo"),
])
def test_un_payload_incompleto_falla_con_un_error_explicito(entrenar, cambio, mensaje):
    salida = entrenar(_payload(**cambio))

    assert salida["exit"] == 1 and mensaje.lower() in salida["error"].lower()


def test_el_escalador_del_svm_se_ajusta_solo_con_el_train_y_viaja_en_el_modelo(entrenar, monkeypatch, tmp_path):
    _referencia(monkeypatch, 0.0)
    body = entrenar(_payload(model_type="svm", hyperparameters={}))["body"]

    modelo = joblib.load(tmp_path / "models" / "svm_1h_BTCUSDT_StressTestStrategy.pkl")
    assert modelo.named_steps["scaler"].n_samples_seen_ == body["data_info"]["velas_entrenamiento"]
    assert modelo.feature_cols == body["feature_cols"]


def _espiar_fit(monkeypatch) -> list[tuple]:
    """Sustituye el ajuste por un modelo de mentira y apunta con qué parámetros y filas se le llamó."""
    class _Falso:
        def predict(self, x):
            return np.zeros(len(x), dtype=int)

    llamadas: list[tuple] = []

    def fit(model_type, params, x, y, class_weight=None):
        llamadas.append((params, x, y))
        return _Falso()

    monkeypatch.setattr(engine_train, "fit_sklearn_model", fit)
    return llamadas


def test_el_svm_ajusta_solo_las_ultimas_filas_como_optimize(entrenar, monkeypatch):
    """Sin tope, un SVM con todo el histórico tarda horas y no es el modelo que busca y guarda optimize."""
    from engine_optimize import _prepare_svm_fit_params

    _referencia(monkeypatch, 1.0)  # no se guarda nada: el modelo es de mentira
    llamadas = _espiar_fit(monkeypatch)
    velas = _dataset(16_400)
    todo = entrenar(_payload(dataset=velas, hyperparameters={}))["body"]["data_info"]
    svm = entrenar(_payload(dataset=velas, model_type="svm", hyperparameters={"C": 2.0}))["body"]["data_info"]

    (_, x_todo, y_todo), (params, x_svm, y_svm) = llamadas
    assert len(x_todo) > 13_000 and len(x_svm) == 12_000 == svm["velas_entrenamiento"]
    np.testing.assert_array_equal(x_svm, x_todo[-12_000:])
    np.testing.assert_array_equal(y_svm, y_todo[-12_000:])
    assert params == _prepare_svm_fit_params({"C": 2.0})
    assert svm["velas_prueba"] == todo["velas_prueba"]


def test_el_svm_con_pocas_filas_usa_todas_con_los_parametros_de_optimize(entrenar, monkeypatch):
    from engine_optimize import _prepare_svm_fit_params

    _referencia(monkeypatch, 1.0)
    llamadas = _espiar_fit(monkeypatch)

    info = entrenar(_payload(model_type="svm", hyperparameters={"C": 2.0}))["body"]["data_info"]

    params, x, _ = llamadas[0]
    assert params == _prepare_svm_fit_params({"C": 2.0}) and len(x) == info["velas_entrenamiento"] < 12_000
    assert info["hiperparametros_aplicados"] == {"C": 2.0}


# ── Datos externos (#192) ────────────────────────────────────────────────────

@pytest.fixture
def con_miedo(monkeypatch):
    monkeypatch.setattr(engine_train, "load_strategy_by_name", lambda nombre: EstrategiaConMiedo())
    _referencia(monkeypatch, 0.0)


def test_la_columna_externa_se_guarda_entre_las_features_y_las_velas_sin_dato_no_entrenan(
        entrenar, con_miedo, monkeypatch, tmp_path):
    todo = entrenar(_payload(external_data=miedo_desde("2023-11-01")))["body"]
    # desde el 2023-11-20: el primer valor se ve el 22 a las 02:00, unas 170 velas después de la primera
    parte = entrenar(_payload(external_data=miedo_desde("2023-11-20")))["body"]

    modelo = joblib.load(tmp_path / "models" / parte["model_saved_at"])
    assert parte["feature_cols"] == modelo.feature_cols
    assert sorted(modelo.feature_cols) == ["ext_miedo_codicia", "ret_1"]
    assert todo["data_info"]["total_velas_usadas"] == 700 - 30 - 1
    desde = 1_700_618_400_000  # 2023-11-22 02:00
    velas_hasta_el_dato = sum(v["timestamp"] + 3_600_000 < desde for v in _dataset())
    assert parte["data_info"]["total_velas_usadas"] == 700 - velas_hasta_el_dato - 1


def test_entrenar_sin_ningun_dato_de_la_serie_falla_y_dice_que_haga_fetch(entrenar, con_miedo):
    salida = entrenar(_payload())

    assert salida["exit"] == 1
    assert "miedo_codicia" in salida["error"]
    assert "haz fetch" in salida["error"]
