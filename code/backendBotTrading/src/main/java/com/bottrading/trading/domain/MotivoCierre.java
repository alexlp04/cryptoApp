package com.bottrading.trading.domain;

/** Por qué se cerró una posición. El motor lo necesita para no volver a entrar en la vela del stop. */
public enum MotivoCierre {
    SIGNAL, STOP, TARGET, TERMINATED, CANCELLED;

    /** El {@code reason} de una señal: si falta o no se conoce, es una salida por señal. */
    public static MotivoCierre de(String motivo) {
        for (MotivoCierre m : values()) {
            if (m.name().equals(motivo)) {
                return m;
            }
        }
        return SIGNAL;
    }

    /** Salida por stop u objetivo: en su vela no se vuelve a entrar. */
    public boolean esProtector() {
        return this == STOP || this == TARGET;
    }
}
