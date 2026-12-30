import logging
import os
import struct
import sys
import threading
import uuid
from typing import Any

import msgpack

PROTOCOL_VERSION = "1.0"
HEADER_BYTES = 4
#: Tope por lectura: una longitud basura no debe reservar gigas de golpe.
MAX_READ_BYTES = 65536

logger = logging.getLogger(__name__)


class _FinDeEntrada(ValueError):
    """stdin se cerró entre dos frames."""


def _read_up_to(stream: Any, size: int) -> bytes:
    """`size` bytes del stream, insistiendo si llegan a trozos; menos solo si se acaba."""
    data = bytearray()
    while len(data) < size:
        chunk = stream.read(min(size - len(data), MAX_READ_BYTES))
        if not chunk:
            break
        data += chunk
    return bytes(data)


def _to_text_keys(value: Any) -> Any:
    if isinstance(value, dict):
        return {
            (k.decode("utf-8") if isinstance(k, (bytes, bytearray)) else k): _to_text_keys(v)
            for k, v in value.items()
        }
    if isinstance(value, list):
        return [_to_text_keys(v) for v in value]
    if isinstance(value, (bytes, bytearray)):
        try:
            return value.decode("utf-8")
        except Exception:  # noqa: BLE001 - bytes no decodificables: se devuelven crudos
            return value
    return value


def read_request_payload(stream: Any = None) -> dict[str, Any]:
    """Lee un request IPC (exactamente un frame) de stdin. Contrato ÚNICO y estricto (v1):

    ``[4 bytes big-endian: longitud] [cuerpo: envelope MessagePack]``

    El envelope es un objeto con ``protocol_version``, ``message_type``,
    ``correlation_id`` y ``payload`` (objeto). Devuelve el ``payload``.
    Cualquier otra forma (JSON plano, msgpack sin frame, frame truncado) se
    rechaza con ``ValueError``: no hay rutas legacy.

    ``stream``: binario con ``read(n)``; por defecto ``sys.stdin.buffer``.
    """
    stream = sys.stdin.buffer if stream is None else stream
    header = _read_up_to(stream, HEADER_BYTES)
    if not header:
        raise _FinDeEntrada("No input data provided")
    if len(header) < HEADER_BYTES:
        raise ValueError(
            f"IPC frame inválido: faltan los {HEADER_BYTES} bytes de longitud "
            f"(recibidos {len(header)})"
        )

    frame_len = struct.unpack(">I", header)[0]
    if frame_len <= 0:
        raise ValueError(f"IPC frame inválido: longitud declarada {frame_len}")
    body = _read_up_to(stream, frame_len)
    if len(body) < frame_len:
        raise ValueError(
            f"IPC frame truncado: se esperaban {frame_len} bytes de cuerpo, "
            f"se recibieron {len(body)}"
        )

    try:
        envelope = msgpack.unpackb(body, raw=False)
    except Exception as exc:
        raise ValueError(f"IPC frame no es MessagePack válido: {exc}") from exc

    envelope = _to_text_keys(envelope)
    if not isinstance(envelope, dict):
        raise ValueError("IPC envelope debe ser un objeto")  # noqa: TRY004 - error de protocolo

    version = envelope.get("protocol_version")
    if version is not None and version != PROTOCOL_VERSION:
        raise ValueError(
            f"Versión de protocolo IPC no soportada: {version!r} "
            f"(esperada {PROTOCOL_VERSION!r})"
        )

    payload = envelope.get("payload")
    if not isinstance(payload, dict):
        raise ValueError(  # noqa: TRY004 - error de protocolo, no de tipo
            "IPC envelope sin 'payload' de tipo objeto"
        )
    return _to_text_keys(payload)


def open_raw_stdin() -> Any:
    """stdin sin buffer, para los motores RT, que lo dejan abierto.

    Un ``BufferedReader`` bloqueado en otro hilo aborta el intérprete al salir, y además se podría quedar
    con bytes del aviso siguiente.
    """
    return open(sys.stdin.fileno(), "rb", buffering=0, closefd=False)


def listen_position_updates(stream: Any, updates: dict[str, dict]) -> threading.Thread:
    """Hilo que deja en ``updates`` el último aviso de Java (``RT_POSITION``) de cada moneda."""

    def escuchar() -> None:
        try:
            while True:
                payload = read_request_payload(stream)
                updates[payload["symbol"]] = payload
        except _FinDeEntrada:
            return
        except Exception:
            logger.exception("Aviso de Java ilegible: el motor sigue, pero ya no escucha más avisos")

    hilo = threading.Thread(target=escuchar, name="avisos-java", daemon=True)
    hilo.start()
    return hilo


def write_response(message_type: str, payload: Any) -> None:
    envelope = {
        "protocol_version": PROTOCOL_VERSION,
        "message_type": message_type,
        "correlation_id": str(uuid.uuid4()),
        "payload": payload,
    }
    body = msgpack.packb(envelope, use_bin_type=True)
    try:
        sys.stdout.buffer.write(struct.pack(">I", len(body)))
        sys.stdout.buffer.write(body)
        sys.stdout.buffer.flush()
    except BrokenPipeError:
        # Java cerró el pipe (timeout, cancelación): no hay a quién responder. Se redirige stdout a
        # /dev/null para que el flush final del intérprete no vuelva a fallar, y se sale limpio.
        os.dup2(os.open(os.devnull, os.O_WRONLY), sys.stdout.fileno())
        sys.exit(0)


def write_error(message_type: str, message: str) -> None:
    write_response(message_type, {"status": "error", "message": message})
