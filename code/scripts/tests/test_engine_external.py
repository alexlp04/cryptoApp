"""test_engine_external.py — El motor de datos externos visto desde Java: frame de entrada y de salida."""
from __future__ import annotations

import io
import struct
import sys
from datetime import date

import engine_external
import msgpack
import pytest
from external_data import Titular, Valor


class _Tubo:
    def __init__(self, datos: bytes = b"") -> None:
        self.buffer = io.BytesIO(datos)


def ejecutar(monkeypatch, payload: dict) -> tuple[int, dict]:
    """Código de salida y frame de respuesta del motor."""
    cuerpo = msgpack.packb({"protocol_version": "1.0", "message_type": "EXTERNAL_DATA_REQUEST",
                            "correlation_id": "1", "payload": payload})
    salida = _Tubo()
    monkeypatch.setattr(sys, "stdin", _Tubo(struct.pack(">I", len(cuerpo)) + cuerpo))
    monkeypatch.setattr(sys, "stdout", salida)
    codigo = 0
    try:
        engine_external.main()
    except SystemExit as fin:
        codigo = int(fin.code or 0)
    crudo = salida.buffer.getvalue()
    assert struct.unpack(">I", crudo[:4])[0] == len(crudo) - 4  # un solo frame, nada suelto en stdout
    return codigo, msgpack.unpackb(crudo[4:], raw=False)


def test_series(monkeypatch):
    pedidas = []

    def falsa(desde, hasta, ultimas):
        pedidas.append((desde, hasta, ultimas))
        return [Valor("funding", "BTC", date(2024, 1, 10), 0.5)], {"fred": "VIXCLS: HTTP 500"}

    monkeypatch.setattr(engine_external, "descargar_series", falsa)

    codigo, respuesta = ejecutar(monkeypatch, {"tipo": "series", "desde": "2017-01-01", "hasta": "2026-12-29",
                                               "ultimas": {"funding": {"BTC": "2026-12-28"}}})

    assert pedidas == [(date(2017, 1, 1), date(2026, 12, 29), {"funding": {"BTC": date(2026, 12, 28)}})]
    assert codigo == 0
    assert respuesta["message_type"] == "EXTERNAL_DATA_RESPONSE"
    assert respuesta["payload"] == {"status": "success", "valores": [["funding", "BTC", "2024-01-10", 0.5]],
                                    "titulares": [], "errores": {"fred": "VIXCLS: HTTP 500"}}


@pytest.mark.parametrize("ultimas", [
    ["funding"],
    {"funding": "2024-01-01"},
    {"funding": {"BTC": "ayer"}},
    {"funding": {"BTC": None}},
])
def test_unas_ultimas_mal_formadas_salen_con_un_error_claro(monkeypatch, ultimas):
    monkeypatch.setattr(engine_external, "descargar_series", lambda *a: ([], {}))

    codigo, respuesta = ejecutar(monkeypatch, {"tipo": "series", "desde": "2017-01-01", "hasta": "2024-01-02",
                                               "ultimas": ultimas})

    assert codigo == 1
    assert "'ultimas' mal formado" in respuesta["payload"]["message"]


def test_titulares(monkeypatch):
    monkeypatch.setattr(engine_external, "descargar_titulares",
                        lambda: ([Titular("biz", "2", 1704888000000, "texto 🚀", 3)], {}))

    codigo, respuesta = ejecutar(monkeypatch, {"tipo": "titulares"})

    assert codigo == 0
    assert respuesta["payload"] == {"status": "success", "valores": [],
                                    "titulares": [["biz", "2", 1704888000000, "texto 🚀", 3]], "errores": {}}


@pytest.mark.parametrize("payload", [
    {},
    {"tipo": "otro"},
    {"tipo": "series"},
    {"tipo": "series", "desde": "ayer", "hasta": "2024-01-01"},
    {"tipo": "series", "desde": 2017, "hasta": "2024-01-01"},
    {"tipo": "series", "desde": "2024-01-02", "hasta": "2024-01-01"},
])
def test_un_pedido_no_valido_sale_con_error(monkeypatch, payload):
    codigo, respuesta = ejecutar(monkeypatch, payload)

    assert codigo == 1
    assert respuesta["payload"]["status"] == "error"
