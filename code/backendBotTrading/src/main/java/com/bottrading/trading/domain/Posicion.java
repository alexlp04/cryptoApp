package com.bottrading.trading.domain;

import java.math.BigDecimal;
import java.time.Instant;

import com.bottrading.shared.domain.BaseEntity;
import com.bottrading.strategy.domain.InstanciaEstrategia;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

@Entity
@Table(name = "posicion")
public class Posicion extends BaseEntity {
    private String simbolo;
    @Column(precision = 18, scale = 8)
    private BigDecimal precioEntrada;
    @Column(precision = 18, scale = 8)
    private BigDecimal margenInvertido; // USD exactos
    private boolean abierta = true;

    @Enumerated(EnumType.STRING)
    @Column(length = 5, nullable = false)
    private Lado lado = Lado.LONG;

    /** Unidades operadas (null en posiciones anteriores a la gestión de riesgo). */
    @Column(precision = 24, scale = 8)
    private BigDecimal unidades;

    @Column(name = "stop_loss", precision = 20, scale = 8)
    private BigDecimal stopLoss;

    @Column(name = "take_profit", precision = 20, scale = 8)
    private BigDecimal takeProfit;

    /** Dinero que se pierde si salta el stop: lo que cuenta como riesgo abierto de la estrategia. */
    @Column(precision = 18, scale = 8)
    private BigDecimal riesgo;

    @Column(precision = 18, scale = 8)
    private BigDecimal comisiones;

    @Column(precision = 20, scale = 8)
    private BigDecimal precioSalida;

    @Column(precision = 20, scale = 8)
    private BigDecimal pnl;

    @Column(name = "fecha_cierre")
    private Instant fechaCierre;

    /** Nulo mientras no se pide la salida y en las posiciones anteriores a la V19. */
    @Enumerated(EnumType.STRING)
    @Column(name = "motivo_cierre", length = 20)
    private MotivoCierre motivoCierre;

    // Solo en posiciones reales. El id de cada orden se guarda antes de enviarla (ver RealTradingService).

    /** Dónde se abrió: con las claves de otro exchange sus órdenes no aparecen. */
    @Column(length = 20)
    private String exchange;

    /** Compra que abre la posición. Mientras {@code unidades} sea null no se sabe si se ha ejecutado. */
    @Column(name = "orden_entrada", length = 36)
    private String ordenEntrada;

    @Column(name = "orden_stop", length = 36)
    private String ordenStop;

    /** Si no es null hay que vender la posición, aunque la orden aún no se haya enviado. */
    @Column(name = "orden_salida", length = 36)
    private String ordenSalida;

    @Column(name = "unidades_vendidas", precision = 24, scale = 8)
    private BigDecimal unidadesVendidas;

    /** Euros cobrados menos pagados, comisiones incluidas: al vender todo es el PnL. */
    @Column(name = "flujo_euros", precision = 20, scale = 8)
    private BigDecimal flujoEuros;

    @ManyToOne
    private InstanciaEstrategia instancia;

    public String getSimbolo() {
        return simbolo;
    }

    public void setSimbolo(String simbolo) {
        this.simbolo = simbolo;
    }

    public BigDecimal getPrecioEntrada() {
        return precioEntrada;
    }

    public void setPrecioEntrada(BigDecimal precioEntrada) {
        this.precioEntrada = precioEntrada;
    }

    public BigDecimal getMargenInvertido() {
        return margenInvertido;
    }

    public void setMargenInvertido(BigDecimal margenInvertido) {
        this.margenInvertido = margenInvertido;
    }

    public Lado getLado() {
        return lado;
    }

    public void setLado(Lado lado) {
        this.lado = lado;
    }

    public boolean isAbierta() {
        return abierta;
    }

    public void setAbierta(boolean abierta) {
        this.abierta = abierta;
    }

    public InstanciaEstrategia getInstancia() {
        return instancia;
    }

    public void setInstancia(InstanciaEstrategia instancia) {
        this.instancia = instancia;
    }

    public BigDecimal getPrecioSalida() {
        return precioSalida;
    }

    public void setPrecioSalida(BigDecimal precioSalida) {
        this.precioSalida = precioSalida;
    }

    public BigDecimal getPnl() {
        return pnl;
    }

    public void setPnl(BigDecimal pnl) {
        this.pnl = pnl;
    }

    public Instant getFechaCierre() {
        return fechaCierre;
    }

    public void setFechaCierre(Instant fechaCierre) {
        this.fechaCierre = fechaCierre;
    }

    public MotivoCierre getMotivoCierre() {
        return motivoCierre;
    }

    public void setMotivoCierre(MotivoCierre motivoCierre) {
        this.motivoCierre = motivoCierre;
    }

    public BigDecimal getUnidades() {
        return unidades;
    }

    public void setUnidades(BigDecimal unidades) {
        this.unidades = unidades;
    }

    public BigDecimal getStopLoss() {
        return stopLoss;
    }

    public void setStopLoss(BigDecimal stopLoss) {
        this.stopLoss = stopLoss;
    }

    public BigDecimal getTakeProfit() {
        return takeProfit;
    }

    public void setTakeProfit(BigDecimal takeProfit) {
        this.takeProfit = takeProfit;
    }

    public BigDecimal getRiesgo() {
        return riesgo;
    }

    public void setRiesgo(BigDecimal riesgo) {
        this.riesgo = riesgo;
    }

    public BigDecimal getComisiones() {
        return comisiones;
    }

    public void setComisiones(BigDecimal comisiones) {
        this.comisiones = comisiones;
    }

    public String getExchange() {
        return exchange;
    }

    public void setExchange(String exchange) {
        this.exchange = exchange;
    }

    public String getOrdenEntrada() {
        return ordenEntrada;
    }

    public void setOrdenEntrada(String ordenEntrada) {
        this.ordenEntrada = ordenEntrada;
    }

    public String getOrdenStop() {
        return ordenStop;
    }

    public void setOrdenStop(String ordenStop) {
        this.ordenStop = ordenStop;
    }

    public String getOrdenSalida() {
        return ordenSalida;
    }

    public void setOrdenSalida(String ordenSalida) {
        this.ordenSalida = ordenSalida;
    }

    public BigDecimal getUnidadesVendidas() {
        return unidadesVendidas;
    }

    public void setUnidadesVendidas(BigDecimal unidadesVendidas) {
        this.unidadesVendidas = unidadesVendidas;
    }

    public BigDecimal getFlujoEuros() {
        return flujoEuros;
    }

    public void setFlujoEuros(BigDecimal flujoEuros) {
        this.flujoEuros = flujoEuros;
    }
}
