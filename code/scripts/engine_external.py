"""Motor de datos externos: Java lo lanza para descargar las series o los titulares (IPC con framing)."""
from __future__ import annotations

import sys
from datetime import date
from typing import Any

from external_data import Titular, Valor, descargar_series, descargar_titulares
from ipc_protocol import read_request_payload, write_error, write_response
from shared_utils import setup_engine_logging

logger = setup_engine_logging("engine_external")


def _descargar(pedido: dict[str, Any]) -> tuple[list[Valor], list[Titular], dict[str, str]]:
    tipo = pedido.get("tipo")
    if tipo == "titulares":
        titulares, errores = descargar_titulares()
        return [], titulares, errores
    if tipo != "series":
        raise ValueError(f"Tipo no válido: {tipo!r}")
    # str(): sin fecha o con un número, fromisoformat da el mismo ValueError que con un texto malo
    desde = date.fromisoformat(str(pedido.get("desde")))
    hasta = date.fromisoformat(str(pedido.get("hasta")))
    if desde > hasta:
        raise ValueError(f"'desde' ({desde}) es posterior a 'hasta' ({hasta})")
    valores, errores = descargar_series(desde, hasta)
    return valores, [], errores


def main() -> None:
    try:
        valores, titulares, errores = _descargar(read_request_payload())
        write_response("EXTERNAL_DATA_RESPONSE", {
            "status": "success",
            "valores": [[v.nombre, v.moneda, v.fecha.isoformat(), v.valor] for v in valores],
            "titulares": [list(t) for t in titulares],
            "errores": errores,
        })
    except Exception as exc:  # frontera del proceso: Java siempre recibe un frame
        logger.exception("Descarga de datos externos fallida")
        write_error("ERROR", str(exc))
        sys.exit(1)


if __name__ == "__main__":
    main()
