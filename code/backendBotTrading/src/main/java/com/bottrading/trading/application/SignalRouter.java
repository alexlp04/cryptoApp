package com.bottrading.trading.application;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategiaRepository;
import com.bottrading.trading.application.port.in.ProcessSignalUseCase;
import com.bottrading.trading.infrastructure.bridge.SignalDTO;

import lombok.RequiredArgsConstructor;

/** Las señales de una estrategia real van al exchange; las demás, a la simulación. */
@Primary
@Service
@RequiredArgsConstructor
public class SignalRouter implements ProcessSignalUseCase {

    private final PaperTradingService simulado;
    private final RealTradingService real;
    private final InstanciaEstrategiaRepository instanciaRepo;
    private final ApplicationEventPublisher eventos;

    @Override
    public void onSignal(Long instanciaId, SignalDTO signal) {
        elegir(instanciaId).onSignal(instanciaId, signal);
        // Procesada, rechazada o ignorada: el motor ya la da por hecha y hay que decirle lo que ha quedado.
        eventos.publishEvent(new PosicionCambiada(instanciaId, signal.getSymbol()));
    }

    @Override
    public void liquidar(Long instanciaId) {
        elegir(instanciaId).liquidar(instanciaId);
    }

    private ProcessSignalUseCase elegir(Long instanciaId) {
        return instanciaRepo.findById(instanciaId).filter(InstanciaEstrategia::isEsReal).isPresent() ? real : simulado;
    }
}
