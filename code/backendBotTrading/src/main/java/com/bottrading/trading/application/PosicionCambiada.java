package com.bottrading.trading.application;

/** Puede haber cambiado lo abierto en una moneda: hay que contárselo al motor de la estrategia. */
public record PosicionCambiada(Long instanciaId, String simbolo) {
}
