package com.bottrading.trading.application;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.context.ApplicationEventPublisher;

import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategiaRepository;
import com.bottrading.trading.infrastructure.bridge.SignalDTO;

class SignalRouterTest {

    @Test
    @DisplayName("Una estrategia real va al exchange y una de papel, nunca")
    void routes_by_mode() {
        PaperTradingService simulado = mock(PaperTradingService.class);
        RealTradingService real = mock(RealTradingService.class);
        InstanciaEstrategiaRepository repo = mock(InstanciaEstrategiaRepository.class);
        InstanciaEstrategia deVerdad = new InstanciaEstrategia();
        deVerdad.setEsReal(true);
        when(repo.findById(1L)).thenReturn(Optional.of(deVerdad));
        when(repo.findById(2L)).thenReturn(Optional.of(new InstanciaEstrategia()));
        SignalRouter router = new SignalRouter(simulado, real, repo, mock(ApplicationEventPublisher.class));
        SignalDTO senal = new SignalDTO();

        router.onSignal(1L, senal);
        router.liquidar(2L);

        verify(real).onSignal(1L, senal);
        verify(simulado).liquidar(2L);
        verifyNoMoreInteractions(real, simulado);
    }

    @Test
    @DisplayName("Tras procesar una señal avisa de que puede haber cambiado la posición; si falla, no (#187)")
    void publishes_after_processing() {
        PaperTradingService simulado = mock(PaperTradingService.class);
        ApplicationEventPublisher eventos = mock(ApplicationEventPublisher.class);
        SignalRouter router = new SignalRouter(simulado, mock(RealTradingService.class),
                mock(InstanciaEstrategiaRepository.class), eventos);
        SignalDTO senal = new SignalDTO();
        senal.setSymbol("BTCEUR");

        router.onSignal(1L, senal);
        InOrder orden = inOrder(simulado, eventos);
        orden.verify(simulado).onSignal(1L, senal);
        orden.verify(eventos).publishEvent(new PosicionCambiada(1L, "BTCEUR"));

        doThrow(new IllegalStateException("sin base")).when(simulado).onSignal(2L, senal);
        assertThrows(IllegalStateException.class, () -> router.onSignal(2L, senal));
        verifyNoMoreInteractions(eventos);
    }
}
