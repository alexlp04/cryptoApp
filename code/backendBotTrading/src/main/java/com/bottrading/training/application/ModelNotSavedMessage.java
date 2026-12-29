package com.bottrading.training.application;

/** Lo que se le dice al usuario cuando `train` u `optimize` no guardan el modelo. */
final class ModelNotSavedMessage {

    private ModelNotSavedMessage() {
    }

    static String of(String reason) {
        return "Modelo NO guardado: " + reason + ". Se mantiene el anterior, si lo había.";
    }
}
