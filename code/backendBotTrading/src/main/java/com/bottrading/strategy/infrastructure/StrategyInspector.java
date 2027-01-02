package com.bottrading.strategy.infrastructure;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.bottrading.config.ProcessExecutorConfig;
import com.bottrading.market.domain.Timeframe;
import com.bottrading.shared.exceptions.StrategyExecutionException;
import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.shared.utils.PathConfig;
import com.bottrading.trading.infrastructure.bridge.PythonProcessSupport;

/**
 * Utilidad para inspeccionar metadata de estrategias Python sin acoplar Java
 * al código interno de cada estrategia.
 */
public final class StrategyInspector {

    private StrategyInspector() {
        throw new UnsupportedOperationException("Clase utilitaria, no instanciar");
    }

    /** Código fijo: el nombre y las rutas llegan por argv, nunca interpolados (sin inyección de código). */
    private static final String INSPECT_CODE = "import os, sys, importlib.util\n"
            + "strategy_path, strategy_name, code_root = sys.argv[1], sys.argv[2], sys.argv[3]\n"
            + "if code_root not in sys.path:\n"
            + "    sys.path.insert(0, code_root)\n"
            + "spec = importlib.util.spec_from_file_location(strategy_name, strategy_path)\n"
            + "mod = importlib.util.module_from_spec(spec)\n"
            + "spec.loader.exec_module(mod)\n"
            + "print(getattr(mod, strategy_name)().get_warmup_period())\n";

    /** Sale con este código si el fallo es de la estrategia; con cualquier otro, de Python o su entorno. */
    private static final int FALLO_DE_LA_ESTRATEGIA = 3;

    /** Fijo, como el de arriba: rutas y símbolos llegan por argv. */
    private static final String CHECK_CODE = "import os, sys, importlib.util\n"
            + "strategy_path, strategy_name, code_root, *symbols = sys.argv[1:]\n"
            + "sys.path[:0] = [code_root, os.path.join(code_root, 'scripts')]\n"
            + "from external_features import moneda_de, series_de\n"
            + "try:\n"
            + "    spec = importlib.util.spec_from_file_location(strategy_name, strategy_path)\n"
            + "    mod = importlib.util.module_from_spec(spec)\n"
            + "    spec.loader.exec_module(mod)\n"
            + "    if 'funding' in series_de(getattr(mod, strategy_name)()):\n"
            + "        for symbol in symbols:\n"
            + "            moneda_de(symbol)\n"
            + "except Exception as e:\n"
            + "    print(str(e) or type(e).__name__, file=sys.stderr)\n"
            + "    sys.exit(" + FALLO_DE_LA_ESTRATEGIA + ")\n";

    private record Salida(int codigo, String stdout, String stderr) {
    }

    public static int getWarmupPeriod(String strategyName) throws Exception {
        if (strategyName == null || strategyName.isBlank()) {
            throw new IllegalArgumentException("strategyName no puede ser null/vacío");
        }

        String safeStrategyName = strategyName.trim();
        Salida salida = ejecutar(INSPECT_CODE, safeStrategyName, List.of());
        String stdout = salida.stdout();

        if (salida.codigo() != 0) {
            String error = salida.stderr().isBlank() ? stdout : salida.stderr();
            throw new IllegalStateException("Error inspeccionando estrategia '" + safeStrategyName + "': " + error);
        }

        String[] lines = stdout.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (line.matches("^-?\\d+$")) {
                return Integer.parseInt(line);
            }
        }

        throw new IllegalStateException("No se pudo parsear warmup de stdout: '" + stdout + "'");
    }

    /**
     * Que las series de EXTERNAL_DATA existan y, si pide funding, que lo haya de cada moneda.
     *
     * @throws ValidationException si la estrategia no vale
     * @throws StrategyExecutionException si no se ha podido comprobar
     */
    static void comprobarDatosExternos(String strategyName, List<String> symbols) {
        Salida salida;
        try {
            salida = ejecutar(CHECK_CODE, strategyName, symbols);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StrategyExecutionException("Comprobación de la estrategia interrumpida", e);
        } catch (IOException | ExecutionException | TimeoutException e) {
            throw new StrategyExecutionException(
                    "No se pudo comprobar la estrategia '" + strategyName + "': " + e.getMessage(), e);
        }
        revisarComprobacion(strategyName, salida.codigo(), salida.stderr());
    }

    static void revisarComprobacion(String strategyName, int codigo, String stderr) {
        if (codigo == 0) {
            return;
        }
        // La última línea: antes puede haber avisos de las librerías.
        String motivo = stderr.strip().lines().reduce("", (anterior, linea) -> linea);
        if (codigo == FALLO_DE_LA_ESTRATEGIA) {
            throw new ValidationException("No se puede lanzar la estrategia '" + strategyName + "': " + motivo);
        }
        throw new StrategyExecutionException("No se pudo comprobar la estrategia '" + strategyName
                + "': Python terminó con código " + codigo + ". " + motivo);
    }

    private static Salida ejecutar(String code, String strategyName, List<String> extra)
            throws IOException, InterruptedException, ExecutionException, TimeoutException {
        // Validar ANTES de ejecutar nada: rechaza '..', separadores y estrategias inexistentes.
        String strategyPath = PathConfig.getValidStrategyPath(strategyName);
        String moduleName = new File(strategyPath).getName().replaceFirst("\\.py$", "");
        String codeRoot = new File(PathConfig.STRATEGIES_DIR).getParent();

        List<String> comando = new ArrayList<>(List.of(
                PathConfig.resolvePythonExecutable(), "-c", code, strategyPath, moduleName, codeRoot));
        comando.addAll(extra);
        ProcessBuilder pb = new ProcessBuilder(comando);
        pb.directory(new File(PathConfig.PROJECT_ROOT));

        Process process = pb.start();
        // Se drenan ambos flujos mientras se espera: si el módulo imprime más de ~64 KB el hijo
        // se bloqueaba escribiendo y waitFor daba un falso timeout.
        CompletableFuture<String> out = CompletableFuture.supplyAsync(() -> readStream(process.getInputStream()));
        CompletableFuture<String> err = CompletableFuture.supplyAsync(() -> readStream(process.getErrorStream()));
        boolean finished = process.waitFor(ProcessExecutorConfig.TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!finished) {
            PythonProcessSupport.destroyForcibly(process, 2, TimeUnit.SECONDS);
            throw new TimeoutException("Timeout consultando la estrategia: " + strategyName);
        }

        return new Salida(process.exitValue(), out.get(5, TimeUnit.SECONDS).trim(), err.get(5, TimeUnit.SECONDS).trim());
    }

    public static int getCandlesRequired(String strategyName, String timeframe, int days) throws Exception {
        return getCandlesRequired(timeframe, days, getWarmupPeriod(strategyName));
    }

    /**
     * Variante para llamantes que ya han resuelto el warmup y no quieren pagar
     * un segundo arranque del interprete de Python.
     */
    public static int getCandlesRequired(String timeframe, int days, int warmup) {
        return (Timeframe.velasPorDiaOrDefault(timeframe) * days) + warmup;
    }

    private static String readStream(InputStream inputStream) {
        try (inputStream) {
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }
}
