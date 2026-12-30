package com.bottrading.strategy.domain;


import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import com.bottrading.shared.domain.BaseEntity;
import com.bottrading.shared.domain.ExchangeSimulado;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

@Entity
@Table(name = "instancia_estrategia")
public class InstanciaEstrategia extends BaseEntity {

    @Column(name = "nombre_estrategia")
    private String nombreEstrategia;

    @Column(name = "nombre_modelo", length = 100)
    private String nombreModelo;

    @Column(name = "wallet_asociada")
    private Long walletAsociada;

    /** Dueño de la estrategia: solo él puede pararla, reanudarla, liquidarla o verla. */
    @Column(name = "usuario_id")
    private Long usuarioId;

    private String timeframe;

    // Base de riesgo (NO cambia durante la estrategia)
    @Column(name = "capital_asignado", precision = 18, scale = 8)
    private BigDecimal capitalAsignado;

    @Column(name = "risk_per_trade", precision = 18, scale = 8)
    private BigDecimal riskPerTrade;

    @Column(name = "capital_reservado", precision = 18, scale = 8)
    private BigDecimal capitalReservado; // RESERVED

    // Estados dinámicos con VALORES POR DEFECTO

    @Column(name = "capital_comprometido", precision = 18, scale = 8)
    private BigDecimal capitalComprometido = BigDecimal.ZERO;

    @Column(name = "riesgo_abierto", precision = 18, scale = 8)
    private BigDecimal riesgoAbierto = BigDecimal.ZERO;

    @Enumerated(EnumType.STRING)
    @Column(length = 20, nullable = false)
    private EstadoEstrategia estado = EstadoEstrategia.CREADA;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "instancia_simbolos", joinColumns = @JoinColumn(name = "instancia_id"))
    @Column(name = "simbolo")
    private List<String> simbolos;

    @Column(name = "es_real")
    private boolean esReal;

    /** Si la aplicación debe reanudarla sola al arrancar: estaba en marcha y no se pausó a mano. */
    @Column(name = "reanudar_al_arrancar", nullable = false)
    private boolean reanudarAlArrancar;

    /** De dónde sale la comisión del paper trading. Una estrategia real paga la que cobre su exchange. */
    @Enumerated(EnumType.STRING)
    @Column(name = "exchange_simulado", length = 20, nullable = false)
    private ExchangeSimulado exchangeSimulado = ExchangeSimulado.POR_DEFECTO;


    public InstanciaEstrategia() {
        super();
    }

    /**
     * Crea una nueva instancia lista para ser ejecutada, aplicando la lógica de negocio básica.
     */
    public static InstanciaEstrategia inicializar(String nombreEstra, String nombreModelo, String tf,
            List<String> coins, boolean isReal, Long walletId,
            BigDecimal risk, BigDecimal capital) {

        InstanciaEstrategia instancia = new InstanciaEstrategia();

        instancia.setNombreEstrategia(nombreEstra);
        instancia.setNombreModelo(nombreModelo);
        instancia.setTimeframe(tf);
        instancia.setCapitalAsignado(capital);
        instancia.setCapitalReservado(capital);
        instancia.setRiskPerTrade(risk);
        instancia.setSimbolos(new ArrayList<>(coins));
        instancia.setEsReal(isReal);
        instancia.setWalletAsociada(walletId);

        return instancia;
    }


    /** Misma estrategia, modelo y temporalidad con alguna moneda en común. La wallet la compara quien busca. */
    public boolean operaLoMismoQue(InstanciaEstrategia otra) {
        return Objects.equals(nombreEstrategia, otra.nombreEstrategia)
                && Objects.equals(nombreModelo, otra.nombreModelo)
                && timeframe.equalsIgnoreCase(otra.timeframe)
                && !Collections.disjoint(simbolos, otra.simbolos);
    }

    public String getNombreEstrategia() {
        return nombreEstrategia;
    }

    public void setNombreEstrategia(String nombreEstrategia) {
        this.nombreEstrategia = nombreEstrategia;
    }

    public String getNombreModelo() {
        return nombreModelo;
    }

    public void setNombreModelo(String nombreModelo) {
        this.nombreModelo = nombreModelo;
    }

    public Long getUsuarioId() {
        return usuarioId;
    }

    public void setUsuarioId(Long usuarioId) {
        this.usuarioId = usuarioId;
    }

    public Long getWalletAsociada() {
        return walletAsociada;
    }

    public void setWalletAsociada(Long walletAsociada) {
        this.walletAsociada = walletAsociada;
    }

    public String getTimeframe() {
        return timeframe;
    }

    public void setTimeframe(String timeframe) {
        this.timeframe = timeframe;
    }

    public BigDecimal getCapitalAsignado() {
        return capitalAsignado;
    }

    public void setCapitalAsignado(BigDecimal capitalAsignado) {
        this.capitalAsignado = capitalAsignado;
    }

    public BigDecimal getRiskPerTrade() {
        return riskPerTrade;
    }

    public void setRiskPerTrade(BigDecimal riskPerTrade) {
        this.riskPerTrade = riskPerTrade;
    }

    public BigDecimal getCapitalReservado() {
        return capitalReservado;
    }

    public void setCapitalReservado(BigDecimal capitalReservado) {
        this.capitalReservado = capitalReservado;
    }

    public BigDecimal getCapitalComprometido() {
        return capitalComprometido;
    }

    public void setCapitalComprometido(BigDecimal capitalComprometido) {
        this.capitalComprometido = capitalComprometido;
    }

    public BigDecimal getRiesgoAbierto() {
        return riesgoAbierto;
    }

    public void setRiesgoAbierto(BigDecimal riesgoAbierto) {
        this.riesgoAbierto = riesgoAbierto;
    }

    public EstadoEstrategia getEstado() {
        return estado;
    }

    public void setEstado(EstadoEstrategia estado) {
        this.estado = estado;
    }

    public List<String> getSimbolos() {
        return simbolos;
    }

    public void setSimbolos(List<String> simbolos) {
        this.simbolos = simbolos;
    }

    public boolean isReanudarAlArrancar() {
        return reanudarAlArrancar;
    }

    public void setReanudarAlArrancar(boolean reanudarAlArrancar) {
        this.reanudarAlArrancar = reanudarAlArrancar;
    }

    public ExchangeSimulado getExchangeSimulado() {
        return exchangeSimulado;
    }

    public void setExchangeSimulado(ExchangeSimulado exchangeSimulado) {
        this.exchangeSimulado = exchangeSimulado;
    }

    public boolean isEsReal() {
        return esReal;
    }

    public void setEsReal(boolean esReal) {
        this.esReal = esReal;
    }

    @Override
    public String toString() {
        return String.format("ID: %d | Estrategia: %s | Modelo: %s | Symbols: %s | Capital: %s | Estado: %s",
                this.getId(),
                this.getNombreEstrategia(),
                this.getNombreModelo() != null ? this.getNombreModelo() : "N/A",
                this.getSimbolos(),
                this.getCapitalReservado() != null ? this.getCapitalReservado().toPlainString() : "0.00",
                this.getEstado());
    }
}