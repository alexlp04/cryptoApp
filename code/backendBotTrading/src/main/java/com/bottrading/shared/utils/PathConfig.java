package com.bottrading.shared.utils;

// Importamos las constantes estáticas
import static com.bottrading.shared.utils.AppConstants.DIR_MODELS;
import static com.bottrading.shared.utils.AppConstants.DIR_RESULTS;
import static com.bottrading.shared.utils.AppConstants.DIR_SCRIPTS;
import static com.bottrading.shared.utils.AppConstants.DIR_STRATEGIES;
import static com.bottrading.shared.utils.AppConstants.EXTENSION_PYTHON;
import static com.bottrading.shared.utils.AppConstants.FILE_ENGINE_AI_RT;
import static com.bottrading.shared.utils.AppConstants.FILE_ENGINE_BACKTEST;
import static com.bottrading.shared.utils.AppConstants.FILE_ENGINE_EXTERNAL;
import static com.bottrading.shared.utils.AppConstants.FILE_ENGINE_OPTIMIZE;
import static com.bottrading.shared.utils.AppConstants.FILE_ENGINE_RT;
import static com.bottrading.shared.utils.AppConstants.FILE_ENGINE_TRAIN;
import static com.bottrading.shared.utils.AppConstants.FILE_FETCHER;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import com.bottrading.shared.exceptions.FileOperationException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class PathConfig {

    private PathConfig() {
        throw new UnsupportedOperationException("Clase de utilidad, no instanciar.");
    }

    /** Extensiones reconocidas para un modelo entrenado, en orden de preferencia. */
    private static final String[] MODEL_EXTENSIONS = {".pkl", ".keras", ".h5"};

    /**
     * Rechaza cualquier componente de ruta que permita escapar del directorio previsto.
     * Criterio único para estrategias y modelos.
     */
    private static boolean contieneTraversal(String... partes) {
        for (String parte : partes) {
            if (parte == null || parte.contains("..") || parte.contains("/") || parte.contains("\\")) {
                return true;
            }
        }
        return false;
    }

    // Detectamos dinámicamente la raíz real del proyecto (carpeta cryptoapp/)
    public static final String PROJECT_ROOT = calculateProjectRoot();
    
    // El código Python está en la carpeta "code/" dentro de PROJECT_ROOT
    public static final String CODE_DIR = resolvePath("code");

    // Definición de carpetas
    public static final String PYTHON_SCRIPTS_DIR = resolvePath("code", DIR_SCRIPTS);
    public static final String STRATEGIES_DIR = resolvePath("code", DIR_STRATEGIES);
    // results/ y models/ viven en la raíz del proyecto (mismo nivel que code/)
    public static final String RESULTS_DIR = resolvePath(DIR_RESULTS);
    public static final String MODELS_DIR = resolvePath(DIR_MODELS);

    // Definición de motores (dentro de code/scripts/)
    public static final String ENGINE_RT_PATH = resolvePath("code", DIR_SCRIPTS, FILE_ENGINE_RT);
    public static final String ENGINE_BACKTEST_PATH = resolvePath("code", DIR_SCRIPTS, FILE_ENGINE_BACKTEST);
    public static final String FETCHER_PATH = resolvePath("code", DIR_SCRIPTS, FILE_FETCHER);
    public static final String ENGINE_TRAIN_PATH = resolvePath("code", DIR_SCRIPTS, FILE_ENGINE_TRAIN);
    public static final String ENGINE_OPTIMIZE_PATH = resolvePath("code", DIR_SCRIPTS, FILE_ENGINE_OPTIMIZE);
    public static final String ENGINE_AI_RT_PATH = resolvePath("code", DIR_SCRIPTS, FILE_ENGINE_AI_RT);
    public static final String ENGINE_EXTERNAL_PATH = resolvePath("code", DIR_SCRIPTS, FILE_ENGINE_EXTERNAL);

    /** Variable de entorno (o propiedad del sistema) que fija la raíz del proyecto, p. ej. dentro de una imagen Docker. */
    static final String PROJECT_ROOT_ENV = "CRYPTOAPP_PROJECT_ROOT";

    private static String calculateProjectRoot() {
        String override = System.getenv(PROJECT_ROOT_ENV);
        return calculateProjectRoot(override != null ? override : System.getProperty("cryptoapp.project-root"),
                System.getProperty("user.dir"));
    }

    /**
     * Raíz explícita si se indica; si no, la primera carpeta ascendente desde userDir que contiene
     * code/backendBotTrading. Sin ninguna de las dos cae a userDir: shortcut, vale mientras la
     * estructura del repositorio viaje con la aplicación (la imagen Docker la copia entera).
     */
    static String calculateProjectRoot(String override, String userDir) {
        if (override != null && !override.isBlank()) {
            return Paths.get(override.trim()).toAbsolutePath().toString();
        }
        Path path = Paths.get(userDir);
        
        // Búsqueda recursiva hacia arriba hasta encontrar la carpeta que contiene "code/backendBotTrading"
        while (path != null) {
            // Si el parent directo contiene la carpeta "backendBotTrading", hemos encontrado la raíz
            Path codeBackendPath = path.resolve("code").resolve("backendBotTrading");
            if (Files.isDirectory(codeBackendPath)) {
                return path.toAbsolutePath().toString();
            }
            
            path = path.getParent();
        }
        
        return userDir;
    }

    private static String resolvePath(String... parts) {
        return Paths.get(PROJECT_ROOT, parts).toString();
    }

    /** Añade la extensión .py si no la trae ya. */
    private static String conExtensionPython(String nombre) {
        return nombre.endsWith(EXTENSION_PYTHON) ? nombre : nombre + EXTENSION_PYTHON;
    }

    public static String getValidStrategyPath(String nombreEntrada) {
        if (contieneTraversal(nombreEntrada)) {
            throw new IllegalArgumentException("Nombre de archivo inválido por seguridad.");
        }

        String nombreLimpio = conExtensionPython(nombreEntrada);

        Path rutaFinal = Paths.get(STRATEGIES_DIR, nombreLimpio);

        if (!Files.exists(rutaFinal)) {
            throw new IllegalArgumentException("No existe la estrategia '" + nombreLimpio + "' en: " + STRATEGIES_DIR);
        }
        return rutaFinal.toAbsolutePath().toString();
    }

    /**
     * Localiza el fichero de un modelo entrenado en el mismo orden que {@code load_model} en model_loader.py:
     * 1) {modelo}_{timeframe}_{symbol}_{estrategia}, si se da la estrategia, 2) nombre libre,
     * 3) {modelo}_{timeframe}_{symbol}, 4) variantes con sufijo de estrategia.
     */
    private static Optional<Path> findModelPath(Path carpeta, String modelo, String estrategia, String timeframe,
            String symbol) {
        String baseName = String.format("%s_%s_%s", modelo, timeframe, symbol);
        List<String> nombres = estrategia == null
                ? List.of(modelo, baseName)
                : List.of(baseName + "_" + estrategia, modelo, baseName);
        for (String nombre : nombres) {
            for (String ext : MODEL_EXTENSIONS) {
                Path candidate = carpeta.resolve(nombre + ext);
                if (Files.exists(candidate)) {
                    return Optional.of(candidate);
                }
            }
        }

        try (var stream = Files.list(carpeta)) {
            return stream
                .filter(p -> esVarianteDeEstrategia(p, baseName))
                .sorted()
                .findFirst();
        } catch (IOException e) {
            // Carpeta de modelos ilegible o inexistente: se trata como "no encontrado"
            return Optional.empty();
        }
    }

    /**
     * Motivo por el que un modelo no se puede usar: no existe, o sus metadatos dicen que se entrenó para otra moneda,
     * temporalidad o estrategia. Vacío si se puede usar.
     */
    public static Optional<String> motivoParaNoUsarModelo(String modelo, String estrategia, String timeframe,
            String symbol) {
        return motivoParaNoUsarModelo(Paths.get(MODELS_DIR), modelo, estrategia, timeframe, symbol);
    }

    static Optional<String> motivoParaNoUsarModelo(Path carpeta, String modelo, String estrategia, String timeframe,
            String symbol) {
        String noEncontrado = "No se encuentra el modelo '" + modelo + "' para " + symbol + " en " + timeframe + ".";
        if (contieneTraversal(modelo, estrategia, timeframe, symbol)) {
            return Optional.of(noEncontrado);
        }
        // El entrenamiento guarda el nombre sin extensión: "X" y "X.py" son la misma estrategia.
        String nombreEstrategia = estrategia.replaceFirst("\\.py$", "");
        Optional<Path> fichero = findModelPath(carpeta, modelo, nombreEstrategia, timeframe, symbol);
        if (fichero.isEmpty()) {
            return Optional.of(noEncontrado);
        }

        JsonNode origen = leerProcedencia(fichero.get());
        String symbolEntrenado = origen.path("symbol").asText(symbol);
        String timeframeEntrenado = origen.path("timeframe").asText(timeframe);
        String estrategiaEntrenada = origen.path("strategy_name").asText(nombreEstrategia);
        if (symbolEntrenado.equals(symbol) && timeframeEntrenado.equals(timeframe)
                && estrategiaEntrenada.equals(nombreEstrategia)) {
            return Optional.empty();
        }
        return Optional.of("El modelo '" + modelo + "' se entrenó para " + symbolEntrenado + " en "
                + timeframeEntrenado + " con " + estrategiaEntrenada + ".");
    }

    /**
     * Bloque "provenance" del .metadata.json que acompaña al modelo. Si no se puede leer se devuelve vacío y el modelo
     * se acepta: Python vuelve a comprobarlo al cargarlo.
     */
    private static JsonNode leerProcedencia(Path modelo) {
        String nombre = modelo.getFileName().toString();
        String sinExtension = nombre.substring(0, nombre.lastIndexOf('.'));
        Path metadatos = modelo.resolveSibling(sinExtension + ".metadata.json");
        try {
            JsonNode origen = new ObjectMapper().readTree(metadatos.toFile()).path("provenance");
            if (origen.isMissingNode()) {
                log.warn("{} no dice para qué se entrenó el modelo: se acepta sin comprobar", metadatos);
            }
            return origen;
        } catch (IOException e) {
            log.warn("No se puede leer {}: el modelo se acepta sin comprobar", metadatos, e);
            return MissingNode.getInstance();
        }
    }

    /** Ficheros de modelos entrenados, por orden alfabético; vacío si no hay carpeta de modelos. */
    public static List<String> listarModelos() {
        try (var stream = Files.list(Paths.get(MODELS_DIR))) {
            return stream.map(p -> p.getFileName().toString())
                    .filter(n -> Arrays.stream(MODEL_EXTENSIONS).anyMatch(n::endsWith))
                    .sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static boolean esVarianteDeEstrategia(Path candidate, String baseName) {
        String name = candidate.getFileName().toString();
        if (!name.startsWith(baseName + "_")) {
            return false;
        }
        for (String ext : MODEL_EXTENSIONS) {
            if (name.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Comprueba si el script de Python de la estrategia existe.
     */
    public static boolean existeEstrategia(String nombreAlgoritmo) {
        return !contieneTraversal(nombreAlgoritmo)
                && Files.exists(Paths.get(STRATEGIES_DIR, conExtensionPython(nombreAlgoritmo)));
    }

    /**
     * Comprueba si el archivo del modelo entrenado existe para ese algoritmo, timeframe y símbolo.
     * Busca como nombre libre, en el formato estándar ({modelo}_{timeframe}_{symbol}) y con sufijo de estrategia.
     */
    public static boolean existeModelo(String modelo, String timeframe, String symbol) {
        return !contieneTraversal(modelo, timeframe, symbol)
                && findModelPath(Paths.get(MODELS_DIR), modelo, null, timeframe, symbol).isPresent();
    }

    /**
     * Obtiene (creándola si hace falta) la carpeta de resultados de una estrategia.
     */
    public static Path getCarpetaEstrategia(String nombreEstrategia) {
        try {
            Path path = Paths.get(RESULTS_DIR, nombreEstrategia);
            if (!Files.exists(path)) {
                Files.createDirectories(path);
            }
            return path;
        } catch (IOException e) {
            throw new FileOperationException("Error al crear carpeta de estrategia: " + e.getMessage(), e);
        }
    }

    /**
     * Ejecutable Python a usar: absoluto si existe, relativo a PROJECT_ROOT si existe ahí, y si no el
     * nombre tal cual (resolución por PATH). Única fuente de verdad para el validador y el runtime.
     */
    public static String resolvePythonExecutable() {
        String pythonExe = AppConstants.PYTHON_EXECUTABLE;
        java.io.File pythonFile = new java.io.File(pythonExe);
        if (pythonFile.isAbsolute() && pythonFile.exists()) {
            return pythonExe;
        }
        java.io.File resolved = Paths.get(PROJECT_ROOT, pythonExe).toFile();
        return resolved.exists() ? resolved.getAbsolutePath() : pythonExe;
    }
}
