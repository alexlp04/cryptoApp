"""test_engine_optimize.py — Tests unitarios del motor de optimización."""
from __future__ import annotations

import json

import numpy as np
import optuna
import pytest
import shared_utils
from engine_optimize import _SUGGEST_FN, _prepare_optuna_sklearn_params
from externos_de_prueba import EstrategiaConMiedo, miedo_desde
from shared_utils import _is_gpu_runtime_error, build_sklearn_model, fit_sklearn_model


@pytest.fixture(autouse=True)
def reset_runtime_gpu_state():
    shared_utils._GPU_RUNTIME_DISABLED_MODELS.clear()
    shared_utils._LOGGED_MODEL_BACKENDS.clear()
    yield
    shared_utils._GPU_RUNTIME_DISABLED_MODELS.clear()
    shared_utils._LOGGED_MODEL_BACKENDS.clear()


class TestOptimizationSearchSpaces:

    def test_should_treat_xgboost_cuda_crash_as_gpu_retryable(self):
        exc = RuntimeError("CUDA error: device ordinal out of range")

        assert _is_gpu_runtime_error(exc) is True

    def test_should_default_xgboost_to_gpu_backend(self):
        model = build_sklearn_model("xgboost", {})

        assert model.get_params()["device"] == "cuda"
        assert model.get_params()["tree_method"] == "hist"

    def test_should_allow_overriding_xgboost_backend_to_cpu(self):
        model = build_sklearn_model("xgboost", {"device": "cpu"})

        assert model.get_params()["device"] == "cpu"

    def test_should_default_lightgbm_to_cpu_backend(self):
        model = build_sklearn_model("lightgbm", {})

        assert model.get_params()["device_type"] == "cpu"

    def test_should_disable_xgboost_gpu_after_first_retryable_failure(self, monkeypatch):
        xgb = pytest.importorskip("xgboost")
        fit_devices: list[str] = []

        def fake_fit(self, x_train, y_train, **kwargs):
            device = self.get_params().get("device", "cpu")
            fit_devices.append(device)
            if device == "cuda":
                raise RuntimeError("CUDA error: device ordinal out of range")
            return self

        monkeypatch.setattr(xgb.XGBClassifier, "fit", fake_fit)

        rng = np.random.default_rng(42)
        x_train = rng.random((24, 4), dtype=np.float32)
        y_train = rng.integers(0, 2, size=24, dtype=np.int32)

        first_model = fit_sklearn_model("xgboost", {}, x_train, y_train)
        second_model = fit_sklearn_model("xgboost", {}, x_train, y_train)

        assert first_model.get_params()["device"] == "cpu"
        assert second_model.get_params()["device"] == "cpu"
        assert fit_devices == ["cuda", "cpu", "cpu"]

    def test_should_build_random_forest_with_cpu_backend_by_default(self):
        model = build_sklearn_model("random_forest", {})

        assert model.__class__.__name__ == "RandomForestClassifier"
        assert type(model).__module__.startswith("sklearn.")

    def test_should_build_svm_with_cpu_backend_by_default(self):
        model = build_sklearn_model("svm", {})

        assert model.named_steps["model"].__class__.__name__ == "SVC"
        assert type(model).__module__.startswith("sklearn.")

    def test_should_fit_random_forest_on_cpu_when_balancing_is_required(self):
        rng = np.random.default_rng(7)
        x_train = rng.random((80, 4), dtype=np.float32)
        y_train = np.array(([0] * 70) + ([1] * 5) + ([2] * 5), dtype=np.int32)

        model = fit_sklearn_model(
            "random_forest",
            {},
            x_train,
            y_train,
            class_weight={0: 0.3, 1: 10.0, 2: 10.0},
        )

        assert model.__class__.__name__ == "RandomForestClassifier"
        assert type(model).__module__.startswith("sklearn.")

    def test_should_not_register_gradient_boosting_search_space(self):
        assert "gradient_boosting" not in _SUGGEST_FN

    def test_should_register_svm_search_space(self):
        assert "svm" in _SUGGEST_FN

    def test_should_disable_probability_for_svm_during_optuna_search(self):
        params = {"kernel": "rbf", "C": 1.0, "gamma": "scale", "probability": True}

        optuna_params = _prepare_optuna_sklearn_params("svm", params)

        assert optuna_params["probability"] is False
        assert optuna_params["max_iter"] == 100_000
        assert optuna_params["cache_size"] == 512
        assert params["probability"] is True

    def test_should_fail_when_gradient_boosting_is_requested(self):
        with pytest.raises(ValueError, match="Tipo de modelo no soportado"):
            build_sklearn_model("gradient_boosting", {})

    def test_should_build_svm_model_from_suggested_params(self):
        trial = optuna.trial.FixedTrial({
            "C": 1.5,
            "kernel": "poly",
            "gamma": "scale",
            "degree": 3,
        })

        params = _SUGGEST_FN["svm"](trial)
        model = build_sklearn_model("svm", params)

        assert model.named_steps["model"].__class__.__name__ == "SVC"
        assert model.get_params()["model__C"] == pytest.approx(1.5)
        assert model.get_params()["model__kernel"] == "poly"
        assert model.get_params()["model__degree"] == 3

# ── Clases ausentes y métricas (#79) ─────────────────────────────────────────

def test_encode_labels_descarta_del_test_las_clases_que_train_no_vio():
    from shared_utils import encode_labels

    enc, _y_train, y_test, keep = encode_labels(np.array([-1, 0, 1, 0]), np.array([0, 1, 2, -1]))

    assert enc.classes_.tolist() == [-1, 0, 1]
    assert keep.tolist() == [True, True, False, True]
    assert y_test.tolist() == [1, 2, 0]


def test_metric_average_es_binary_solo_con_etiquetas_0_1():
    from shared_utils import metric_average

    assert metric_average(np.array([0, 1]), np.array([1, 1])) == "binary"
    # 3 clases entrenadas pero test ⊂ {0, 2}: pos_label=1 no existe → no puede ser binary
    assert metric_average(np.array([0, 2]), np.array([2, 0])) == "macro"


def test_contiguous_classes():
    from engine_optimize import _contiguous_classes

    assert _contiguous_classes(np.array([0, 1, 2, 1]))
    assert not _contiguous_classes(np.array([0, 2, 2]))


# ── Objetivo de Optuna: errores = FAIL, poda real (#90) ──────────────────────

def _objective_fixture(monkeypatch, model_type="random_forest"):
    import engine_optimize as eo
    import pandas as pd
    from sklearn.preprocessing import LabelEncoder

    rng = np.random.default_rng(1)
    n = 120
    x = rng.normal(size=(n, 3))
    y = rng.integers(0, 3, size=n)
    ts = np.arange(n, dtype=np.int64)
    df = pd.DataFrame({"timestamp": ts, "close": 1.0})
    enc = LabelEncoder().fit([-1, 0, 1])
    monkeypatch.setattr(eo, "run_backtest_with_predictions",
                        lambda *a, **k: {"win_rate": 50.0, "profit_factor": 1.0, "sharpe": 0.5, "op_totales": 20})
    log: list = []
    objective = eo._make_objective(model_type, x, y, df, object(), ts, "BTCUSDT", 3, log, enc)
    return eo, objective, log


def test_un_trial_roto_queda_como_fail_y_no_como_pruned(monkeypatch):
    eo, objective, log = _objective_fixture(monkeypatch)
    monkeypatch.setattr(eo, "fit_sklearn_model", lambda *a, **k: (_ for _ in ()).throw(ValueError("boom")))

    study = optuna.create_study(direction="maximize")
    study.optimize(objective, n_trials=2, catch=(Exception,))

    estados = {t.state for t in study.trials}
    assert estados == {optuna.trial.TrialState.FAIL}
    assert "ValueError: boom" in log[0]["error"]


def test_el_objetivo_reporta_por_fold_y_el_pruner_puede_podar(monkeypatch):
    _, objective, _ = _objective_fixture(monkeypatch)

    # ThresholdPruner(lower=2): f1 ∈ [0,1] < 2 → poda en cuanto hay un report
    study = optuna.create_study(direction="maximize", pruner=optuna.pruners.ThresholdPruner(lower=2.0))
    study.optimize(objective, n_trials=2, catch=(Exception,))

    assert all(t.state == optuna.trial.TrialState.PRUNED for t in study.trials)


# ── El modelo final se entrena como se puntuó en los trials (#74) ────────────

def test_balanced_class_weight_compensa_la_clase_minoritaria():
    from engine_optimize import _balanced_class_weight

    pesos = _balanced_class_weight(np.array([0] * 9 + [1]))

    assert pesos[1] > pesos[0]
    assert pesos[1] == pytest.approx(5.0)


def test_el_modelo_sklearn_final_recibe_class_weight(monkeypatch):
    import engine_optimize as eo

    capturado = {}

    class _Modelo:
        def predict(self, x):
            return np.zeros(len(x), dtype=int)

    def fake_fit(model_type, params, x, y, class_weight=None):
        capturado["class_weight"] = class_weight
        return _Modelo()

    monkeypatch.setattr(eo, "fit_sklearn_model", fake_fit)
    y = np.array([0] * 9 + [1])

    eo._train_sklearn_final(
        "random_forest", {}, np.zeros((10, 2)), y, np.zeros((3, 2)), ["a", "b"],
        "S", 1, "1h", "BTCUSDT", None,
    )

    assert capturado["class_weight"] == eo._balanced_class_weight(y)


# ── La red neuronal multiclase se puntúa con argmax, no con umbral 0,5 (#61) ─

class _FakeKeras:
    def __init__(self, raw):
        self._raw = np.asarray(raw)

    def predict(self, x, batch_size=None, verbose=0):
        return self._raw


def test_predict_labels_multiclase_usa_argmax():
    from engine_optimize import _predict_labels

    # con el umbral 0,5 sobre softmax esto daba [1, 1, 0] aplanado y de forma incorrecta
    probs = [[0.1, 0.2, 0.7], [0.6, 0.3, 0.1], [0.2, 0.5, 0.3]]

    assert _predict_labels(_FakeKeras(probs), None).tolist() == [2, 0, 1]


def test_predict_labels_binario_usa_umbral():
    from engine_optimize import _predict_labels

    assert _predict_labels(_FakeKeras([[0.9], [0.2]]), None).tolist() == [1, 0]


def test_el_cv_deja_un_hueco_de_una_vela_entre_train_y_validacion(monkeypatch):
    eo, objective, _ = _objective_fixture(monkeypatch)
    tamanos = []

    class _Modelo:
        def predict(self, x):
            return np.zeros(len(x), dtype=int)

    def fake_fit(model_type, params, x, y, class_weight=None):
        tamanos.append(len(x))
        return _Modelo()

    monkeypatch.setattr(eo, "fit_sklearn_model", fake_fit)
    study = optuna.create_study(direction="maximize")
    study.optimize(objective, n_trials=1, catch=(Exception,))

    # n=120, 3 folds → sin gap los trains medirían 30/60/90; con gap=1: 29/59/89
    assert tamanos[:3] == [29, 59, 89]


# ── Un único constructor Keras (#100) — requiere TensorFlow ─────────────────

def _datos(n_classes: int, n: int = 120):
    rng = np.random.default_rng(7)
    x = rng.normal(size=(n, 4)).astype("float32")
    y = rng.integers(0, n_classes, size=n)
    return x, y


_PARAMS_RAPIDOS = {"epochs": 2, "batch_size": 32, "hidden_layers": 1, "neurons": 8,
                   "dropout_rate": 0.1, "learning_rate": 0.01}


@pytest.mark.parametrize("n_classes, salida", [(2, 1), (3, 3)])
def test_fit_keras_mlp_construye_la_salida_segun_las_clases(n_classes, salida):
    pytest.importorskip("tensorflow")
    from engine_optimize import _fit_keras_mlp

    x, y = _datos(n_classes)

    model = _fit_keras_mlp(x, y, _PARAMS_RAPIDOS, n_classes, None)

    assert model.output_shape[-1] == salida
    assert model.predict(x[:5], verbose=0).shape == (5, salida)


def test_fit_keras_mlp_fija_las_unidades_por_n_classes_aunque_al_fold_le_falte_una_clase():
    pytest.importorskip("tensorflow")
    from engine_optimize import _fit_keras_mlp

    x, _ = _datos(3)
    y_sin_clase_2 = np.random.default_rng(1).integers(0, 2, size=len(x))  # el fold solo ve 0 y 1

    model = _fit_keras_mlp(x, y_sin_clase_2, _PARAMS_RAPIDOS, 3, None)

    assert model.output_shape[-1] == 3


def test_el_entrenamiento_final_neuronal_prepara_los_metadatos():
    pytest.importorskip("tensorflow")
    from engine_optimize import _train_neural_final
    from shared_utils import encode_labels

    x, y = _datos(3)
    encoder, y_enc, _, _ = encode_labels(y - 1, y - 1)  # etiquetas originales -1/0/1

    _model, filename, y_pred, meta = _train_neural_final(
        "neural_network", _PARAMS_RAPIDOS, x, y_enc, x[:10], ["a", "b", "c", "d"], "Estrategia", 20,
        "1h", "BTCUSDT", encoder, train_end_ts=12345)

    assert filename.endswith(".keras")
    assert meta["train_end_ts"] == 12345 and meta["label_classes"] == [-1, 0, 1]
    assert y_pred.shape == (10,)


def test_la_evaluacion_cv_neuronal_devuelve_las_siete_metricas():
    pytest.importorskip("tensorflow")
    from engine_optimize import _build_and_eval_neural_network

    x, y = _datos(3, n=150)

    resultado = _build_and_eval_neural_network(x, y, _PARAMS_RAPIDOS, cv_folds=2)

    assert len(resultado) == 7 and all(np.isfinite(v) for v in resultado)


# ── Score con todos los folds, poda de la red y modelo final = modelo evaluado (#74 #90) ──

def test_el_score_promedia_el_backtest_de_todos_los_folds(monkeypatch):
    eo, objective, log = _objective_fixture(monkeypatch)
    llamadas = []
    monkeypatch.setattr(eo, "run_backtest_with_predictions",
                        lambda *a, **k: llamadas.append(1) or {"win_rate": 50.0, "profit_factor": 1.0, "sharpe": 0.5, "op_totales": 20})

    study = optuna.create_study(direction="maximize")
    study.optimize(objective, n_trials=1, catch=(Exception,))

    assert len(llamadas) == 3  # cv_folds=3: antes solo se hacía backtest del último fold
    assert log[0]["status"] == "COMPLETE"


# ── Nota de Optuna: F1 y Sharpe, y nada si apenas opera (#183) ───────────────

def test_la_nota_es_un_cuarto_de_f1_y_tres_de_sharpe_llevado_de_menos_uno_a_dos():
    from engine_optimize import _compute_composite_score

    assert _compute_composite_score(0.4, 0.5, 40, 0.0) == pytest.approx(0.25 * 0.4 + 0.75 * 0.5)
    assert _compute_composite_score(0.4, -3.0, 40, 0.0) == pytest.approx(0.25 * 0.4)
    assert _compute_composite_score(0.4, 9.0, 40, 0.0) == pytest.approx(0.25 * 0.4 + 0.75)
    assert _compute_composite_score(0.4, 0.5, 40, 0.15) == pytest.approx(0.25 * 0.4 + 0.75 * 0.5 - 0.2)


def test_una_operacion_con_suerte_puntua_menos_que_cuarenta_con_sharpe_uno():
    from engine_optimize import _compute_composite_score

    suerte = _compute_composite_score(0.9, 5.0, 1, 0.0)
    el_peor_que_opera = _compute_composite_score(0.0, -9.0, 40, 1.0)

    assert suerte < el_peor_que_opera < _compute_composite_score(0.4, 1.0, 40, 0.0)
    assert _compute_composite_score(0.4, 1.0, 9, 0.0) == suerte
    assert _compute_composite_score(0.4, 1.0, 10, 0.0) > 0.0


def test_el_sharpe_se_promedia_sin_recortar_y_las_operaciones_se_suman(monkeypatch):
    eo, objective, log = _objective_fixture(monkeypatch)
    folds = iter([(3.0, 4), (-2.0, 4), (0.5, 4)])

    def simular(*args, **kwargs):
        sharpe, operaciones = next(folds)
        return {"win_rate": 50.0, "profit_factor": 1.0, "sharpe": sharpe, "op_totales": operaciones}

    monkeypatch.setattr(eo, "run_backtest_with_predictions", simular)

    optuna.create_study(direction="maximize").optimize(objective, n_trials=1, catch=(Exception,))

    assert log[0]["sharpe_cv"] == pytest.approx(0.5) and log[0]["op_totales"] == 12
    assert log[0]["win_rate_cv"] == 0.5 and log[0]["composite_score"] != 0  # con 12 operaciones puntúa


def _anotar_senales(monkeypatch, eo, recibidas):
    """Señales falsas (7) y una simulación que anota lo que le llega."""
    def simular(strategy, df, predicciones, *args, **kwargs):
        recibidas.append(set(predicciones.tolist()))
        return {"win_rate": 50.0, "profit_factor": 1.0, "sharpe": 0.5, "op_totales": 20}

    monkeypatch.setattr(eo, "senales_del_modelo", lambda model, tipo, x, clases: (np.full(len(x), 7), None))
    monkeypatch.setattr(eo, "run_backtest_with_predictions", simular)


def test_los_folds_simulan_las_senales_del_motor_en_vivo(monkeypatch):
    """Optuna debe elegir con la regla del motor en vivo (#194)."""
    eo, objective, _ = _objective_fixture(monkeypatch)
    recibidas: list[set] = []
    _anotar_senales(monkeypatch, eo, recibidas)

    optuna.create_study(direction="maximize").optimize(objective, n_trials=1, catch=(Exception,))

    assert recibidas == [{7}] * 3


def test_los_folds_de_la_red_tambien_las_simulan(monkeypatch):
    pytest.importorskip("tensorflow")
    import engine_optimize as eo
    import pandas as pd
    from sklearn.preprocessing import LabelEncoder

    x, y = _datos(3, n=150)
    ts = np.arange(150, dtype=np.int64)
    recibidas: list[set] = []
    _anotar_senales(monkeypatch, eo, recibidas)

    eo._build_and_eval_neural_network(
        x, y, _PARAMS_RAPIDOS, cv_folds=2, df_enriched=pd.DataFrame({"timestamp": ts, "close": 1.0}),
        strategy=object(), timestamps=ts, symbol="BTCUSDT", label_encoder=LabelEncoder().fit([-1, 0, 1]))

    assert recibidas == [{7}] * 2


def test_la_red_se_poda_tras_el_primer_fold_si_el_pruner_lo_pide():
    pytest.importorskip("tensorflow")
    from engine_optimize import _build_and_eval_neural_network

    class _Trial:
        def __init__(self):
            self.reports = []

        def report(self, value, step):
            self.reports.append(step)

        def should_prune(self):
            return True

    trial = _Trial()
    x, y = _datos(3, n=150)

    with pytest.raises(optuna.TrialPruned):
        _build_and_eval_neural_network(x, y, _PARAMS_RAPIDOS, cv_folds=3, trial=trial)

    assert trial.reports == [0]  # no entrenó los otros folds


def test_best_params_incluye_los_parametros_fijos():
    from engine_optimize import _SUGGEST_FN

    study = optuna.create_study(direction="maximize")
    study.optimize(lambda t: float(_SUGGEST_FN["xgboost"](t)["max_depth"]), n_trials=1)

    completos = _SUGGEST_FN["xgboost"](optuna.trial.FixedTrial(study.best_trial.params))

    assert completos["random_state"] == 42 and completos["eval_metric"] == "logloss"
    assert "random_state" not in study.best_trial.params


def test_el_svm_final_usa_las_mismas_filas_que_optuna(monkeypatch):
    import engine_optimize as eo

    vistas = {}
    monkeypatch.setattr(eo, "OPTUNA_SVM_MAX_SAMPLES", 50)

    def fake_fit(model_type, params, x, y, class_weight=None):
        vistas["n"] = len(x)
        return type("M", (), {"predict": lambda self, xx: np.zeros(len(xx), dtype=int)})()

    monkeypatch.setattr(eo, "fit_sklearn_model", fake_fit)
    x, y = _datos(2, n=200)

    modelo, _, _ = eo._train_sklearn_final("svm", {"C": 1.0, "kernel": "rbf"}, x, y, x[:5], ["a"], "S", 1,
                                           "1h", "BTCUSDT", None)

    assert vistas["n"] == 50
    assert (modelo.trained_symbol, modelo.trained_timeframe) == ("BTCUSDT", "1h")


# ── Entrypoint completo (main) ───────────────────────────────────────────────

def _optimize_payload(**override) -> dict:
    import pandas as pd
    rng = np.random.default_rng(11)
    n = 900
    close = 40_000.0 * np.exp(np.cumsum(rng.normal(0, 0.004, n)))
    dataset = pd.DataFrame({
        "timestamp": 1_700_000_000_000 + np.arange(n) * 3_600_000,
        "open": close * 0.999, "high": close * 1.004, "low": close * 0.996,
        "close": close, "volume": rng.uniform(100, 500, n),
    }).to_dict("records")
    return {"model_type": "random_forest", "symbol": "BTCUSDT", "timeframe": "1h", "n_trials": 2, "cv_folds": 2,
            "strategy_name": "StressTestStrategy", "warmup_candles": 30, "dataset": dataset, **override}


@pytest.fixture
def optimizar(tmp_path, monkeypatch):
    import engine_optimize
    monkeypatch.setattr(engine_optimize, "project_root", str(tmp_path))
    monkeypatch.setattr(shared_utils, "PROJECT_ROOT", str(tmp_path))
    monkeypatch.delenv("CRYPTOAPP_OPTUNA_STORAGE", raising=False)
    salida: dict = {}

    def run(payload: dict) -> dict:
        monkeypatch.setattr(engine_optimize, "read_request_payload", lambda: payload)
        monkeypatch.setattr(engine_optimize, "write_response", lambda tipo, body: salida.update(tipo=tipo, body=body))
        monkeypatch.setattr(engine_optimize, "write_error", lambda code, msg: salida.update(error=msg))
        try:
            engine_optimize.main()
        except SystemExit as exc:
            salida["exit"] = exc.code
        return salida

    return run


def _referencia(monkeypatch, valor: float) -> None:
    """Fija el F1 a superar: con datos al azar, que un modelo lo supere o no sería cuestión de suerte."""
    import engine_optimize
    monkeypatch.setattr(engine_optimize, "baseline_f1", lambda *a: valor)


def test_main_optimiza_y_guarda_el_mejor_modelo_firmado(optimizar, monkeypatch, tmp_path):
    _referencia(monkeypatch, 0.0)
    salida = optimizar(_optimize_payload())

    assert salida["tipo"] == "OPTIMIZE_RESPONSE", salida.get("error")
    assert salida["body"]["status"] in ("success", "warning")
    modelos = list((tmp_path / "models").glob("*.pkl"))
    assert len(modelos) == 1 and modelos[0].with_suffix(".manifest.json").exists()
    assert salida["body"]["model_saved_at"] == modelos[0].name and "not_saved_reason" not in salida["body"]
    meta = json.loads(modelos[0].with_suffix(".metadata.json").read_text())
    assert meta["provenance"]["symbol"] == "BTCUSDT" and meta["provenance"]["metrics"]["f1_baseline"] == 0.0


@pytest.mark.parametrize("model_type", ["random_forest", "neural_network"])
def test_main_no_sustituye_el_modelo_si_no_supera_la_referencia(optimizar, monkeypatch, tmp_path, model_type):
    payload = _optimize_payload(model_type=model_type, n_trials=1)
    if model_type == "neural_network":
        import engine_optimize
        monkeypatch.setitem(engine_optimize._SUGGEST_FN, model_type, lambda trial: dict(_PARAMS_RAPIDOS))
    _referencia(monkeypatch, 0.0)
    assert optimizar(dict(payload))["body"]["model_saved_at"]
    antes = {f.name: f.read_bytes() for f in (tmp_path / "models").iterdir()}

    _referencia(monkeypatch, 1.0)
    body = optimizar(dict(payload))["body"]

    assert body["model_saved_at"] is None
    assert "no supera la referencia sin modelo (1,000)" in body["not_saved_reason"]
    assert {f.name: f.read_bytes() for f in (tmp_path / "models").iterdir()} == antes


def test_main_sin_modelo_anterior_no_crea_nada_si_es_malo(optimizar, monkeypatch, tmp_path):
    _referencia(monkeypatch, 1.0)

    assert optimizar(_optimize_payload(n_trials=1))["body"]["model_saved_at"] is None
    assert not list((tmp_path / "models").glob("*"))


def test_main_rechaza_un_tipo_de_modelo_desconocido(optimizar):
    salida = optimizar(_optimize_payload(model_type="adivino"))

    assert salida["exit"] == 1 and "no reconocido" in salida["error"]


def test_los_pesos_de_clase_de_cada_fold_no_ven_su_validacion(optimizar, monkeypatch):
    import engine_optimize as eo
    vistos: list[tuple] = []
    real = eo.fit_sklearn_model

    def espia(model_type, params, x, y, class_weight=None):
        vistos.append((np.asarray(y), class_weight))
        return real(model_type, params, x, y, class_weight=class_weight)

    monkeypatch.setattr(eo, "fit_sklearn_model", espia)
    assert optimizar(_optimize_payload(n_trials=1))["tipo"] == "OPTIMIZE_RESPONSE"

    assert len(vistos) == 3  # dos folds y el modelo final
    for y, pesos in vistos:
        assert pesos == pytest.approx(eo._balanced_class_weight(y))


def test_el_resultado_de_optimizar_trae_f1_de_train_y_baseline(optimizar):
    finales = optimizar(_optimize_payload(n_trials=1))["body"]["final_metrics"]

    assert {"f1", "f1_train", "f1_baseline"} <= finales.keys()
    assert finales["f1_train"] > finales["f1_baseline"]


# ── Datos externos (#192) ────────────────────────────────────────────────────

@pytest.fixture
def con_miedo(monkeypatch):
    import engine_optimize
    monkeypatch.setattr(engine_optimize, "load_strategy", lambda nombre: EstrategiaConMiedo())
    _referencia(monkeypatch, 0.0)


def test_optimizar_usa_la_columna_externa_en_features_folds_y_backtest_final(optimizar, con_miedo, monkeypatch):
    import engine_optimize
    original = engine_optimize.run_backtest_with_predictions
    columnas = []

    def espia(strategy, df, *args, **kwargs):
        columnas.append(bool(df["ext_miedo_codicia"].notna().all()))
        return original(strategy, df, *args, **kwargs)

    monkeypatch.setattr(engine_optimize, "run_backtest_with_predictions", espia)

    salida = optimizar(_optimize_payload(n_trials=1, external_data=miedo_desde("2023-11-20")))

    assert salida["tipo"] == "OPTIMIZE_RESPONSE", salida.get("error")
    assert sorted(salida["body"]["feature_cols"]) == ["ext_miedo_codicia", "ret_1"]
    assert columnas == [True] * 3  # los dos folds y el test, sin ninguna vela sin dato
    assert salida["body"]["data_info"]["total_filas"] < 900 - 150  # sin las velas anteriores al primer dato


def test_optimizar_sin_ningun_dato_de_la_serie_falla_y_dice_que_haga_fetch(optimizar, con_miedo):
    salida = optimizar(_optimize_payload())

    assert salida["exit"] == 1
    assert "miedo_codicia" in salida["error"]
    assert "haz fetch" in salida["error"]
