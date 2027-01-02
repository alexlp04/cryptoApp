package com.bottrading.wallet.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.bottrading.shared.exceptions.ValidationException;
import com.bottrading.user.domain.Usuario;
import com.bottrading.user.infrastructure.SessionManager;
import com.bottrading.wallet.application.port.out.WalletRepositoryPort;
import com.bottrading.wallet.domain.Wallet;
import com.bottrading.wallet.domain.WalletType;

/** Alta de wallets y consulta por nombre, siempre dentro del usuario de la sesión. */
class WalletApplicationServiceTest {

    private final WalletRepositoryPort repositorio = mock(WalletRepositoryPort.class);
    private final SessionManager session = mock(SessionManager.class);
    private final WalletApplicationService service = new WalletApplicationService(repositorio, session);

    @BeforeEach
    void sesion() {
        Usuario usuario = mock(Usuario.class);
        when(usuario.getId()).thenReturn(5L);
        when(session.getCurrentUser()).thenReturn(usuario);
        when(repositorio.save(any(Wallet.class))).thenAnswer(llamada -> llamada.getArgument(0));
    }

    private Wallet guardada() {
        ArgumentCaptor<Wallet> wallet = ArgumentCaptor.forClass(Wallet.class);
        verify(repositorio).save(wallet.capture());
        return wallet.getValue();
    }

    @Test
    @DisplayName("crea la wallet del usuario con los dos saldos iguales, de papel y sin activar")
    void crea_wallet() {
        service.crearWallet("principal", new BigDecimal("1000"), false);

        Wallet wallet = guardada();
        assertEquals("principal", wallet.getNombre());
        assertEquals(5L, wallet.getUsuarioId());
        assertEquals(new BigDecimal("1000"), wallet.getBalanceReal());
        assertEquals(new BigDecimal("1000"), wallet.getBalanceDisponible());
        assertEquals(WalletType.PAPER, wallet.getType());
        assertFalse(wallet.isActive());
    }

    @Test
    @DisplayName("un saldo inicial de 0 se admite")
    void saldo_cero() {
        service.crearWallet("vacia", BigDecimal.ZERO, false);

        assertEquals(BigDecimal.ZERO, guardada().getBalanceReal());
    }

    @Test
    @DisplayName("nombre repetido del mismo usuario: error y no guarda")
    void nombre_repetido() {
        when(repositorio.existsByUsuarioIdAndNombre(5L, "principal")).thenReturn(true);

        assertThrows(ValidationException.class,
                () -> service.crearWallet("principal", new BigDecimal("1000"), false));

        verify(repositorio, never()).save(any());
    }

    @Test
    @DisplayName("saldo negativo: error y no guarda")
    void saldo_negativo() {
        assertThrows(ValidationException.class,
                () -> service.crearWallet("principal", new BigDecimal("-0.01"), false));

        verify(repositorio, never()).save(any());
    }

    @Test
    @DisplayName("getBalance y obtenerIdPorNombre buscan con el id del usuario de la sesión")
    void consulta_la_wallet_propia() {
        Wallet wallet = new Wallet();
        wallet.setId(9L);
        wallet.setBalanceReal(new BigDecimal("1000"));
        wallet.setBalanceDisponible(new BigDecimal("400"));
        when(repositorio.findByUsuarioIdAndNombre(5L, "principal")).thenReturn(Optional.of(wallet));

        assertEquals(new BigDecimal("1000"), service.getBalance("principal"));
        assertEquals(9L, service.obtenerIdPorNombre("principal"));
    }

    @Test
    @DisplayName("una wallet que no es del usuario de la sesión no se encuentra")
    void wallet_ajena() {
        Wallet ajena = new Wallet();
        ajena.setId(9L);
        ajena.setBalanceReal(new BigDecimal("1000"));
        when(repositorio.findByUsuarioIdAndNombre(6L, "de-otro")).thenReturn(Optional.of(ajena));

        assertThrows(ValidationException.class, () -> service.getBalance("de-otro"));
        assertThrows(ValidationException.class, () -> service.obtenerIdPorNombre("de-otro"));

        verify(repositorio, never()).findByUsuarioIdAndNombre(6L, "de-otro");
    }
}
