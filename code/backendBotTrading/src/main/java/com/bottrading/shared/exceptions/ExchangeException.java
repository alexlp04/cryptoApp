package com.bottrading.shared.exceptions;

/** Fallo al hablar con el exchange. */
public class ExchangeException extends TradingServiceException {

    private final boolean incierta;

    /** @param incierta true si no se sabe si la orden llegó a ejecutarse: hay que buscarla antes de repetirla */
    public ExchangeException(String message, boolean incierta, Throwable cause) {
        super(message, cause);
        this.incierta = incierta;
    }

    public ExchangeException(String message) {
        this(message, false, null);
    }

    public boolean isIncierta() {
        return incierta;
    }
}
