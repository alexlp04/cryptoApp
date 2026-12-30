package com.bottrading.trading.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.bottrading.shared.domain.ExchangeSimulado;
import com.bottrading.strategy.domain.EstadoEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategia;
import com.bottrading.strategy.domain.InstanciaEstrategiaRepository;
import com.bottrading.trading.application.port.in.AccountingUseCase;
import com.bottrading.trading.application.port.out.PosicionRepositoryPort;
import com.bottrading.trading.domain.Posicion;
import com.bottrading.trading.infrastructure.bridge.ProcessedSignalRegistry;
import com.bottrading.trading.infrastructure.bridge.SignalDTO;

/**
 * Paridad con el backtest: las mismas operaciones dan el mismo PnL neto en Java (paper trading) que en
 * {@code backtest_engine.run_backtest} (Python), con 10 000 de capital, riesgo del 1 %, 0,05 % de slippage y la
 * comisión por lado del exchange (Bit2Me 0,60 %, Bitvavo 0,25 %). Si cambian los costes o el dimensionado hay que
 * regenerar los esperados en los dos lados a la vez.
 *
 * <p>Cómo se regeneran: con una estrategia mínima (capital 10000, riesgo 0.01, {@code allow_short} en los cortos)
 * que entra en la primera de dos velas y sale en la segunda, se llama a
 * {@code run_backtest(estrategia, df, "BTCUSDT", fee_rate=0.006)} y el PnL es {@code stats["retorno_total"]}.
 * Velas (timestamp, open, high, low, close): {@code (0,100,100,100,100)} y
 * {@code (1,100,max(100,c),min(100,c),c)}, con {@code c} el precio de cierre de la fila. {@code should_sell} /
 * {@code should_cover} solo son ciertas en la segunda vela cuando el motivo es SIGNAL.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BacktestParityTest {

    @Mock
    private AccountingUseCase accountingService;
    @Mock
    private InstanciaEstrategiaRepository instanciaRepo;
    @Mock
    private PosicionRepositoryPort posicionRepo;
    @Mock
    private ProcessedSignalRegistry signalRegistry;

    @InjectMocks
    private PaperTradingService service;

    @org.mockito.Spy
    private org.springframework.transaction.support.TransactionTemplate tx =
            new org.springframework.transaction.support.TransactionTemplate(
                    org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class));

    @ParameterizedTest(name = "{0}")
    @DisplayName("El PnL neto de Java coincide con el del backtest de Python")
    @CsvSource({
        // nombre, exchange, apertura, stop, objetivo, cierre, precio de cierre, motivo, PnL del backtest
        "BIT2ME largo cerrado por señal,      BIT2ME,  BUY,   95,  120, SELL,  110, SIGNAL, 170.99069306930687",
        "BIT2ME corto cerrado por señal,      BIT2ME,  SHORT, 105,  90, COVER,  95, SIGNAL, 73.91118811881279",
        "BIT2ME largo que salta el stop,      BIT2ME,  BUY,   95,  120, SELL,   95, STOP, -124.10920792079196",
        "BIT2ME largo que llega al objetivo,  BIT2ME,  BUY,   95,  120, SELL,  120, TARGET, 368.904950495049",
        "BIT2ME corto que salta el stop,      BIT2ME,  SHORT, 105,  90, COVER, 105, STOP, -125.39633663366294",
        "BIT2ME corto que llega al objetivo,  BIT2ME,  SHORT, 105,  90, COVER,  90, TARGET, 174.4613861386133",
        "BITVAVO largo cerrado por señal,      BITVAVO, BUY,   95,  120, SELL,  110, SIGNAL, 185.54480198019883",
        "BITVAVO corto cerrado por señal,      BITVAVO, SHORT, 105,  90, COVER,  95, SIGNAL, 87.4258663366345",
        "BITVAVO largo que salta el stop,      BITVAVO, BUY,   95,  120, SELL,   95, STOP, -110.59418316831761",
        "BITVAVO largo que llega al objetivo,  BITVAVO, BUY,   95,  120, SELL,  120, TARGET, 384.15594059405885",
        "BITVAVO corto que salta el stop,      BITVAVO, SHORT, 105,  90, COVER, 105, STOP, -111.18824257425695",
        "BITVAVO corto que llega al objetivo,  BITVAVO, SHORT, 105,  90, COVER,  90, TARGET, 187.6262376237628",
    })
    void should_match_the_python_backtest(String nombre, ExchangeSimulado exchange, String apertura, String stop,
            String objetivo, String cierre, String precioCierre, String motivo, String pnlEsperado) {
        InstanciaEstrategia inst = InstanciaEstrategia.inicializar("Estrategia", "modelo", "1h",
                List.of("BTCUSDT"), false, 1L, new BigDecimal("0.01"), new BigDecimal("10000"));
        inst.setExchangeSimulado(exchange);
        inst.setId(10L);
        inst.setEstado(EstadoEstrategia.ACTIVA);
        inst.setWalletAsociada(1L);
        inst.setCapitalReservado(new BigDecimal("10000"));
        inst.setCapitalComprometido(BigDecimal.ZERO);
        inst.setRiesgoAbierto(BigDecimal.ZERO);
        when(instanciaRepo.findByIdWithLock(10L)).thenReturn(Optional.of(inst));
        when(posicionRepo.existsByInstanciaAndSimboloAndAbiertaTrue(any(), anyString())).thenReturn(false);
        when(posicionRepo.save(any(Posicion.class))).thenAnswer(inv -> inv.getArgument(0));

        SignalDTO abrir = senal(apertura, "100", "SIGNAL", 1L);
        abrir.setStopLoss(new BigDecimal(stop));
        abrir.setTakeProfit(new BigDecimal(objetivo));
        service.onSignal(10L, abrir);
        ArgumentCaptor<Posicion> guardada = ArgumentCaptor.forClass(Posicion.class);
        verify(posicionRepo).save(guardada.capture());
        when(posicionRepo.findByInstanciaAndSimboloAndAbiertaTrue(any(), eq("BTCUSDT")))
                .thenReturn(Optional.of(guardada.getValue()));

        service.onSignal(10L, senal(cierre, precioCierre, motivo, 2L));

        ArgumentCaptor<BigDecimal> pnl = ArgumentCaptor.forClass(BigDecimal.class);
        verify(accountingService).closeTrade(any(), eq(10L), any(), pnl.capture(), any(), any());
        assertEquals(Double.parseDouble(pnlEsperado), pnl.getValue().doubleValue(), 1e-4, nombre);
    }

    private SignalDTO senal(String accion, String precio, String motivo, long timestamp) {
        SignalDTO s = new SignalDTO();
        s.setAction(accion);
        s.setSymbol("BTCUSDT");
        s.setPrice(new BigDecimal(precio));
        s.setTimeframe("1h");
        s.setTimestamp(timestamp);
        s.setReason(motivo);
        return s;
    }
}
