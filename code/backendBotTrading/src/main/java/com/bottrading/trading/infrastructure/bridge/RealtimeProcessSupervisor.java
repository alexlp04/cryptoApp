package com.bottrading.trading.infrastructure.bridge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.bottrading.external.application.TablaExterna;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.shared.exceptions.PythonProcessException;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessagePackCodec;
import com.bottrading.trading.infrastructure.bridge.protocol.IpcMessageType;
import com.bottrading.shared.utils.PathConfig;

import lombok.extern.slf4j.Slf4j;

/**
 * Supervisor de bajo nivel para el ciclo de vida de procesos Python.
 * Gestiona: inicialización, envío de configuración, y destrucción de procesos.
 * 
 * Responsabilidad única: operaciones CRUD sobre procesos del SO.
 */
@Slf4j
@Service
public class RealtimeProcessSupervisor {

    private final PythonBridgeFacade pythonBridgeFacade;

    public RealtimeProcessSupervisor(PythonBridgeFacade pythonBridgeFacade) {
        this.pythonBridgeFacade = pythonBridgeFacade;
    }

    /**
     * Inicia un nuevo proceso Python para la estrategia.
     */
    public Process iniciarProcesoPython(InstanciaEstrategia instancia) throws PythonProcessException {
        String scriptPath = resolverScriptPath(instancia);
        
        log.info("Arrancando proceso Python: {} (ID: {})", instancia.getNombreEstrategia(), instancia.getId());
        
        try {
            return pythonBridgeFacade.startProcess(
                    "trading-rt-" + instancia.getId(),
                    scriptPath,
                    false,
                    Collections.emptyList());
            
        } catch (PythonBridgeExecutionException e) {
            throw new PythonProcessException("Fallo al iniciar proceso Python: " + e.getMessage(), e);
        }
    }

    /**
     * Destruye un proceso forzosamente.
     */
    public void destroyProcessForcibly(Process process) {
        if (process != null && process.isAlive()) {
            log.warn("Destruyendo proceso Python forzadamente");
            pythonBridgeFacade.destroyProcess(process);
        }
    }

    /**
     * Envía la configuración inicial al proceso Python por STDIN, que queda abierto para los avisos.
     */
    public void enviarPayload(Process process, InstanciaEstrategia instancia, List<String> symbols,
            Map<String, Map<String, Object>> posicionesAbiertas, Map<String, Long> vigiladaHasta,
            Map<String, Long> ultimasSalidas, TablaExterna externos) throws PythonProcessException {
        Map<String, Object> payload = construirPayload(instancia, symbols, posicionesAbiertas, vigiladaHasta);
        payload.put("last_stops", ultimasSalidas);
        payload.put("external_data", externos.comoPayload());
        escribir(process, IpcMessageType.RT_SIGNAL, payload);
        log.debug("Payload enviado a proceso RT: {}", instancia.getId());
    }

    /**
     * Dice al motor en marcha lo que de verdad hay abierto en una moneda.
     *
     * @param posicion  stop, objetivo y lado; nulo si no hay nada abierto
     * @param pararonEn cuándo saltó el último stop u objetivo (ms UTC); nulo si nunca
     */
    public void enviarPosicion(Process process, String simbolo, Map<String, Object> posicion, Long pararonEn)
            throws PythonProcessException {
        Map<String, Object> payload = new HashMap<>();
        payload.put("symbol", simbolo);
        payload.put("position", posicion);
        payload.put("stopped_at", pararonEn);
        escribir(process, IpcMessageType.RT_POSITION, payload);
    }

    /** Filas nuevas de los datos externos: el motor las añade a las que ya tiene. */
    public void enviarDatosExternos(Process process, TablaExterna externos) throws PythonProcessException {
        escribir(process, IpcMessageType.RT_EXTERNAL, Map.of("external_data", externos.comoPayload()));
    }

    /** Sin cerrar el stdin: cerrarlo deja al motor sin avisos. El proceso se mata al parar la estrategia. */
    private static void escribir(Process process, IpcMessageType tipo, Map<String, Object> payload)
            throws PythonProcessException {
        try {
            IpcMessagePackCodec.writeEnvelope(process.getOutputStream(), tipo, payload);
        } catch (IOException e) {
            throw new PythonProcessException("Error al enviar " + tipo + " a Python: " + e.getMessage(), e);
        }
    }

    private String resolverScriptPath(InstanciaEstrategia instancia) {
        if (instancia.getNombreModelo() != null && !instancia.getNombreModelo().isEmpty()) {
            return PathConfig.ENGINE_AI_RT_PATH;  // Script para Modelos de ML
        } else {
            return PathConfig.ENGINE_RT_PATH;     // Script estándar
        }
    }

    /**
     * @param posicionesAbiertas stop y objetivo de lo que Java ya tiene abierto por símbolo, para que el
     *                           motor siga protegiéndolo tras un reinicio
     * @param vigiladaHasta      hasta qué hora se vigiló cada símbolo, para que revise lo que pasó después
     */
    Map<String, Object> construirPayload(InstanciaEstrategia instancia, List<String> symbols,
            Map<String, Map<String, Object>> posicionesAbiertas, Map<String, Long> vigiladaHasta) {
        Map<String, Object> payload = new HashMap<>();

        if (instancia.getNombreEstrategia() != null && !instancia.getNombreEstrategia().isBlank()) {
            payload.put("strategy_path", PathConfig.getValidStrategyPath(instancia.getNombreEstrategia()));
        }
        payload.put("symbols", new ArrayList<>(symbols));
        payload.put("timeframe", instancia.getTimeframe());
        payload.put("capital", instancia.getCapitalReservado());
        payload.put("is_real", instancia.isEsReal());
        payload.put("open_positions", posicionesAbiertas);
        payload.put("watched_until", vigiladaHasta);
        if (instancia.getRiskPerTrade() != null) {
            payload.put("risk_per_trade", instancia.getRiskPerTrade());
        }

        // Agregar modelo si existe (para estrategias de IA)
        if (instancia.getNombreModelo() != null && !instancia.getNombreModelo().isEmpty()) {
            payload.put("model_name", instancia.getNombreModelo());
        }

        return payload;
    }
}
