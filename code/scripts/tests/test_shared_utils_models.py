"""test_shared_utils_models.py — Construcción y entrenamiento de modelos clásicos."""
from __future__ import annotations

import numpy as np
import pytest
from shared_utils import (
    baseline_f1,
    build_sklearn_model,
    fit_sklearn_model,
    metric_average,
    reason_not_to_save,
)


@pytest.mark.parametrize("model_type", ["xgboost", "lightgbm"])
def test_learning_rate_llega_a_los_modelos_de_boosting(model_type):
    # Optuna lo optimiza para XGBoost/LightGBM; antes se descartaba en silencio (#68).
    model = build_sklearn_model(model_type, {"learning_rate": 0.29}, prefer_gpu=False)

    assert model.get_params()["learning_rate"] == 0.29


def test_learning_rate_se_sigue_filtrando_en_modelos_que_no_lo_aceptan():
    model = build_sklearn_model("logistic_regression", {"learning_rate": 0.29, "epochs": 5})

    assert "model__learning_rate" not in model.get_params()


def test_peso_de_clase_se_aplica_una_sola_vez():
    # class_weight del constructor × sample_weight de fit elevaba el peso al cuadrado (#69).
    rng = np.random.default_rng(0)
    x = rng.normal(size=(60, 3))
    y = np.array([0] * 50 + [1] * 10)

    model = fit_sklearn_model("random_forest", {"n_estimators": 5}, x, y, class_weight={0: 0.6, 1: 3.0})

    assert model.get_params()["class_weight"] is None


def test_un_error_de_gpu_en_random_forest_no_reintenta_ni_desactiva_la_gpu(monkeypatch):
    import shared_utils

    llamadas = []

    def fit_roto(self, x, y, **kwargs):
        llamadas.append(1)
        raise RuntimeError("CUDA error: out of memory")

    from sklearn.ensemble import RandomForestClassifier
    monkeypatch.setattr(RandomForestClassifier, "fit", fit_roto)
    shared_utils._GPU_RUNTIME_DISABLED_MODELS.clear()

    with pytest.raises(RuntimeError):
        fit_sklearn_model("random_forest", {}, np.zeros((6, 2)), np.array([0, 1, 0, 1, 0, 1]))

    assert llamadas == [1]  # sin segundo intento
    assert "random_forest" not in shared_utils._GPU_RUNTIME_DISABLED_MODELS


@pytest.mark.parametrize("nombre", ["os", "../x", "a.b", "", "  "])
def test_load_strategy_by_name_no_importa_modulos_arbitrarios(nombre):
    import shared_utils

    with pytest.raises(ValueError):
        shared_utils.load_strategy_by_name(nombre)


# ── Escalado del SVM y la regresión logística (#32) ─────────────────────────

def _datos_desbalanceados():
    rng = np.random.default_rng(3)
    y = (rng.random(400) < 0.15).astype(int)
    return rng.normal(0, 1, (400, 2)) + 0.8 * y[:, None], y


@pytest.mark.parametrize("model_type", ["svm", "logistic_regression"])
def test_la_escala_de_una_feature_no_cambia_las_predicciones(model_type):
    x, y = _datos_desbalanceados()
    en_tanto_por_uno = x * [1.0, 0.001]  # un retorno (0,001) junto a un indicador de rango normal

    normal = fit_sklearn_model(model_type, {}, x, y).predict(x)
    escalada = fit_sklearn_model(model_type, {}, en_tanto_por_uno, y).predict(en_tanto_por_uno)

    assert (normal == escalada).mean() > 0.99


@pytest.mark.parametrize("model_type", ["svm", "logistic_regression"])
def test_los_pesos_de_clase_llegan_al_modelo_a_traves_del_pipeline(model_type):
    x, y = _datos_desbalanceados()

    sin_pesos = fit_sklearn_model(model_type, {}, x, y).predict(x)
    con_pesos = fit_sklearn_model(model_type, {}, x, y, class_weight={0: 0.6, 1: 3.3}).predict(x)

    assert con_pesos.sum() > 2 * max(sin_pesos.sum(), 1)  # la clase rara pesa más: se predice más


def test_predecir_siempre_la_clase_mayoritaria_no_puede_parecer_un_buen_modelo():
    from sklearn.metrics import f1_score
    y = np.array([1] * 90 + [0] * 5 + [2] * 5)
    siempre_neutral = np.ones_like(y)

    assert f1_score(y, siempre_neutral, average=metric_average(y), zero_division=0) < 0.34


def test_el_baseline_es_el_mejor_de_mayoritaria_y_azar():
    y = np.array([1] * 90 + [0] * 5 + [2] * 5)

    assert 0.3 < baseline_f1(y, y, "macro") < 0.45
    assert baseline_f1(np.zeros(10, int), np.ones(10, int), "binary") == 0.0  # nunca vio la clase del test


def test_solo_se_guarda_un_modelo_que_supera_la_referencia():
    assert reason_not_to_save(0.46, 0.45) is None
    assert reason_not_to_save(0.4112, 0.4121) == "F1 0,411 no supera la referencia sin modelo (0,412)"
    assert reason_not_to_save(0.45, 0.45) is not None  # igualarla no es aportar nada
    assert reason_not_to_save(float("nan"), 0.45) is not None
