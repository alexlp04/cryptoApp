package com.bottrading.wallet.application.port.in;

import java.math.BigDecimal;
import java.util.List;

/**
 * Puerto de entrada para gestión de wallets.
 */
public interface WalletManagementUseCase {

    void crearWallet(String nombre, BigDecimal saldoInicial, boolean isReal);

    /** Wallet de papel de un usuario concreto, sin sesión de CLI (API de control). Devuelve su id. */
    Long crearWalletDePapel(Long usuarioId, String nombre, BigDecimal saldoInicial);

    List<String> listarWallets();

    BigDecimal getBalance(String nombre);

    Long obtenerIdPorNombre(String nombreWallet);
}
