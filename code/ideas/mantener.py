"""Tener todas las monedas a partes iguales: lo que se gana sin decidir nada."""


class Idea:
    NOMBRE = "mantener"

    def posiciones(self, panel):
        return panel.close.notna() / len(panel.close.columns)
