"""test_ipc_protocol.py — Tests unitarios del protocolo IPC MessagePack con framing."""
from __future__ import annotations

import io
import pathlib
import struct
import subprocess
import sys

import msgpack
import pytest
from ipc_protocol import (
    _to_text_keys,
    listen_java_messages,
    read_request_payload,
    write_error,
    write_response,
)

# ─── Helpers ─────────────────────────────────────────────────────────────────

def _build_framed(payload: dict, message_type: str = "TEST_REQUEST") -> bytes:
    """Construye un mensaje IPC con framing 4-byte big-endian."""
    envelope = {
        "protocol_version": "1.0",
        "message_type": message_type,
        "correlation_id": "test-uuid-123",
        "payload": payload,
    }
    body = msgpack.packb(envelope, use_bin_type=True)
    return struct.pack(">I", len(body)) + body


def _parse_stdout(buf: io.BytesIO) -> dict:
    """Decodifica la respuesta escrita en el buffer de stdout."""
    buf.seek(0)
    frame_len = struct.unpack(">I", buf.read(4))[0]
    return msgpack.unpackb(buf.read(frame_len), raw=False)


def _fake_stdout(buf: io.BytesIO):
    return type("FakeStdout", (), {"buffer": buf})()


def _fake_stdin(data: bytes):
    return type("FakeStdin", (), {"buffer": io.BytesIO(data)})()


# ─── Tests: _to_text_keys ────────────────────────────────────────────────────

class TestToTextKeys:

    def test_should_convert_bytes_keys_to_strings(self):
        # Given
        raw = {b"symbol": b"BTCUSDT"}
        # When
        result = _to_text_keys(raw)
        # Then
        assert result == {"symbol": "BTCUSDT"}

    def test_should_handle_nested_dicts_recursively(self):
        # Given
        raw = {b"outer": {b"inner": b"value"}}
        # When
        result = _to_text_keys(raw)
        # Then
        assert result == {"outer": {"inner": "value"}}

    def test_should_convert_bytes_values_in_lists(self):
        # Given
        raw = {b"items": [b"a", b"b"]}
        # When
        result = _to_text_keys(raw)
        # Then
        assert result == {"items": ["a", "b"]}

    def test_should_pass_through_str_keys_unchanged(self):
        # Given
        raw = {"key": "value"}
        # When
        result = _to_text_keys(raw)
        # Then
        assert result == {"key": "value"}

    def test_should_return_empty_dict_for_empty_input(self):
        assert _to_text_keys({}) == {}

    def test_should_handle_mixed_key_types(self):
        # Given
        raw = {b"bytes_key": "str_val", "str_key": b"bytes_val"}
        # When
        result = _to_text_keys(raw)
        # Then
        assert "bytes_key" in result
        assert "str_key" in result

    def test_should_pass_through_numeric_values(self):
        # Given
        raw = {b"count": 42, b"price": 3.14}
        # When
        result = _to_text_keys(raw)
        # Then
        assert result == {"count": 42, "price": 3.14}


# ─── Tests: read_request_payload ─────────────────────────────────────────────

class TestReadRequestPayload:

    def test_should_parse_framed_msgpack_envelope(self, monkeypatch):
        # Given
        payload = {"symbol": "BTCUSDT", "timeframe": "1h"}
        monkeypatch.setattr(sys, "stdin", _fake_stdin(_build_framed(payload)))
        # When
        result = read_request_payload()
        # Then
        assert result["symbol"] == "BTCUSDT"
        assert result["timeframe"] == "1h"

    def test_should_return_dict_with_string_keys_from_framed(self, monkeypatch):
        # Given
        payload = {"model_type": "xgboost", "n_trials": 50}
        monkeypatch.setattr(sys, "stdin", _fake_stdin(_build_framed(payload)))
        # When
        result = read_request_payload()
        # Then
        assert all(isinstance(k, str) for k in result)

    def test_should_reject_plain_json(self, monkeypatch):
        # Given — JSON plano ya NO se acepta (contrato estricto framed-only)
        import json
        monkeypatch.setattr(sys, "stdin", _fake_stdin(json.dumps({"symbol": "ETHUSDT"}).encode()))
        # When / Then
        with pytest.raises(ValueError):
            read_request_payload()

    def test_should_reject_unframed_msgpack(self, monkeypatch):
        # Given — msgpack sin frame ya NO se acepta
        raw = msgpack.packb({"strategy_name": "StressTestStrategy"}, use_bin_type=True)
        monkeypatch.setattr(sys, "stdin", _fake_stdin(raw))
        # When / Then
        with pytest.raises(ValueError):
            read_request_payload()

    def test_should_reject_truncated_frame(self, monkeypatch):
        # Given — la longitud declara más bytes de los que hay
        payload = {"symbol": "BTCUSDT"}
        framed = _build_framed(payload)
        truncated = framed[:-3]  # recorta el cuerpo
        monkeypatch.setattr(sys, "stdin", _fake_stdin(truncated))
        # When / Then
        with pytest.raises(ValueError, match="truncado"):
            read_request_payload()

    def test_should_reject_zero_length_frame(self, monkeypatch):
        # Given — longitud 0 en el header
        monkeypatch.setattr(sys, "stdin", _fake_stdin(struct.pack(">I", 0)))
        # When / Then
        with pytest.raises(ValueError):
            read_request_payload()

    def test_should_reject_header_shorter_than_4_bytes(self, monkeypatch):
        # Given
        monkeypatch.setattr(sys, "stdin", _fake_stdin(b"\x00\x01"))
        # When / Then
        with pytest.raises(ValueError):
            read_request_payload()

    def test_should_reject_envelope_without_payload_object(self, monkeypatch):
        # Given — envelope sin payload de tipo objeto
        body = msgpack.packb({"protocol_version": "1.0", "message_type": "X"}, use_bin_type=True)
        raw = struct.pack(">I", len(body)) + body
        monkeypatch.setattr(sys, "stdin", _fake_stdin(raw))
        # When / Then
        with pytest.raises(ValueError, match="payload"):
            read_request_payload()

    def test_should_reject_unsupported_protocol_version(self, monkeypatch):
        # Given
        body = msgpack.packb(
            {"protocol_version": "9.9", "message_type": "X", "payload": {"a": 1}},
            use_bin_type=True)
        raw = struct.pack(">I", len(body)) + body
        monkeypatch.setattr(sys, "stdin", _fake_stdin(raw))
        # When / Then
        with pytest.raises(ValueError, match="protocolo"):
            read_request_payload()

    def test_should_raise_value_error_when_stdin_is_empty(self, monkeypatch):
        # Given
        monkeypatch.setattr(sys, "stdin", _fake_stdin(b""))
        # When / Then
        with pytest.raises(ValueError, match="No input data"):
            read_request_payload()

    def test_should_preserve_nested_payload_structure(self, monkeypatch):
        # Given
        payload = {"velas": [{"close": "40000", "volume": "1.5"}]}
        monkeypatch.setattr(sys, "stdin", _fake_stdin(_build_framed(payload)))
        # When
        result = read_request_payload()
        # Then
        assert isinstance(result["velas"], list)
        assert result["velas"][0]["close"] == "40000"


# ─── Tests: el canal que se queda abierto ────────────────────────────────────

class _DeByteEnByte(io.BytesIO):
    """Stream que entrega un byte por lectura, como puede hacer un pipe sin buffer."""

    def read(self, size=-1):
        return super().read(min(size, 1))


class TestCanalAbierto:

    def test_dos_frames_seguidos_se_leen_de_uno_en_uno(self):
        stream = io.BytesIO(_build_framed({"n": 1}) + _build_framed({"n": 2}))

        assert read_request_payload(stream) == {"n": 1}
        assert read_request_payload(stream) == {"n": 2}

    def test_las_lecturas_parciales_se_completan(self):
        stream = _DeByteEnByte(_build_framed({"n": 1}) + _build_framed({"n": 2}))

        assert read_request_payload(stream) == {"n": 1}
        assert read_request_payload(stream) == {"n": 2}

    def test_el_hilo_deja_el_ultimo_aviso_de_cada_moneda_y_termina_con_stdin(self, caplog):
        avisos = [{"symbol": "BTCUSDT", "stopped_at": 1}, {"symbol": "ETHUSDT", "stopped_at": 2},
                  {"symbol": "BTCUSDT", "stopped_at": 3}]
        updates: dict = {}
        stream = io.BytesIO(b"".join(_build_framed(a, "RT_POSITION") for a in avisos))

        hilo = listen_java_messages(stream, updates, lambda tabla: None)
        hilo.join(5)

        assert not hilo.is_alive()
        assert hilo.daemon
        assert updates == {"BTCUSDT": avisos[2], "ETHUSDT": avisos[1]}
        assert caplog.records == []

    def test_mezcla_posiciones_y_datos_externos_y_un_dato_roto_no_corta_los_avisos(self, caplog):
        externos: list = []

        def anadir(tabla):
            if tabla == "roto":
                raise ValueError("tabla rota")
            externos.append(tabla)

        stream = io.BytesIO(
            _build_framed({"symbol": "BTCUSDT", "stopped_at": 1}, "RT_POSITION")
            + _build_framed({"external_data": {"n": 1}}, "RT_EXTERNAL")
            + _build_framed({"external_data": "roto"}, "RT_EXTERNAL")
            + _build_framed({}, "RT_EXTERNAL")
            + _build_framed({"x": 1}, "RT_DESCONOCIDO")
            + _build_framed({"symbol": "ETHUSDT", "stopped_at": 2}, "RT_POSITION")
            + _build_framed({"external_data": {"n": 2}}, "RT_EXTERNAL"))
        updates: dict = {}

        hilo = listen_java_messages(stream, updates, anadir)
        hilo.join(5)

        assert externos == [{"n": 1}, {"n": 2}]
        assert set(updates) == {"BTCUSDT", "ETHUSDT"}
        assert [r.levelname for r in caplog.records] == ["ERROR", "ERROR", "WARNING"]

    @pytest.mark.parametrize("basura", [b"esto no es un frame", b"\x00\x00",
                                        _build_framed({"sin": "moneda"}, "RT_POSITION")])
    def test_con_basura_deja_de_escuchar_sin_lanzar(self, caplog, basura):
        updates: dict = {}
        stream = io.BytesIO(basura + _build_framed({"symbol": "BTCUSDT"}, "RT_POSITION"))

        hilo = listen_java_messages(stream, updates, lambda tabla: None)
        hilo.join(5)

        assert not hilo.is_alive()
        assert updates == {}
        assert [r.levelname for r in caplog.records] == ["ERROR"]

    def test_el_motor_sale_con_su_codigo_con_stdin_aun_abierto(self):
        hijo = """
import sys, time
from ipc_protocol import listen_java_messages, open_raw_stdin, read_request_payload
stdin = open_raw_stdin()
read_request_payload(stdin)
listen_java_messages(stdin, {}, lambda tabla: None)
time.sleep(0.2)  # que el hilo llegue a bloquearse leyendo
sys.exit(3)
"""
        scripts = pathlib.Path(__file__).resolve().parent.parent
        with subprocess.Popen([sys.executable, "-c", hijo], cwd=scripts,
                              stdin=subprocess.PIPE, stderr=subprocess.PIPE) as proceso:
            proceso.stdin.write(_build_framed({"symbols": []}))
            proceso.stdin.flush()
            codigo = proceso.wait(timeout=20)  # sin cerrar stdin
            errores = proceso.stderr.read().decode()

        assert codigo == 3, errores
        assert "Fatal Python error" not in errores


# ─── Tests: write_response ────────────────────────────────────────────────────

class TestWriteResponse:

    def test_should_write_framed_msgpack_to_stdout(self, monkeypatch):
        # Given
        buf = io.BytesIO()
        monkeypatch.setattr(sys, "stdout", _fake_stdout(buf))
        # When
        write_response("TEST_RESPONSE", {"status": "ok"})
        # Then
        envelope = _parse_stdout(buf)
        assert envelope["message_type"] == "TEST_RESPONSE"
        assert envelope["payload"]["status"] == "ok"

    def test_should_include_correlation_id_in_envelope(self, monkeypatch):
        # Given
        buf = io.BytesIO()
        monkeypatch.setattr(sys, "stdout", _fake_stdout(buf))
        # When
        write_response("RESPONSE", {"x": 1})
        # Then
        envelope = _parse_stdout(buf)
        assert "correlation_id" in envelope
        assert len(envelope["correlation_id"]) > 0

    def test_should_include_protocol_version_1_0(self, monkeypatch):
        # Given
        buf = io.BytesIO()
        monkeypatch.setattr(sys, "stdout", _fake_stdout(buf))
        # When
        write_response("RESPONSE", {})
        # Then
        envelope = _parse_stdout(buf)
        assert envelope["protocol_version"] == "1.0"

    def test_should_write_correct_frame_length_prefix(self, monkeypatch):
        # Given
        buf = io.BytesIO()
        monkeypatch.setattr(sys, "stdout", _fake_stdout(buf))
        # When
        write_response("R", {"data": list(range(100))})
        # Then — frame_len debe coincidir exactamente con el cuerpo
        buf.seek(0)
        frame_len = struct.unpack(">I", buf.read(4))[0]
        body = buf.read()
        assert len(body) == frame_len

    def test_should_generate_unique_correlation_id_per_call(self, monkeypatch):
        # Given
        buf1, buf2 = io.BytesIO(), io.BytesIO()
        monkeypatch.setattr(sys, "stdout", _fake_stdout(buf1))
        write_response("R", {})
        monkeypatch.setattr(sys, "stdout", _fake_stdout(buf2))
        write_response("R", {})
        # Then
        env1 = _parse_stdout(buf1)
        env2 = _parse_stdout(buf2)
        assert env1["correlation_id"] != env2["correlation_id"]

    def test_should_serialise_list_payload_correctly(self, monkeypatch):
        # Given
        buf = io.BytesIO()
        monkeypatch.setattr(sys, "stdout", _fake_stdout(buf))
        # When
        write_response("INDICATORS_RESPONSE", {"indicadores": [{"id": 1, "tipo": "RSI_14"}]})
        # Then
        envelope = _parse_stdout(buf)
        assert envelope["payload"]["indicadores"][0]["tipo"] == "RSI_14"


# ─── Tests: write_error ───────────────────────────────────────────────────────

class TestWriteError:

    def test_should_write_error_status_in_payload(self, monkeypatch):
        # Given
        buf = io.BytesIO()
        monkeypatch.setattr(sys, "stdout", _fake_stdout(buf))
        # When
        write_error("ERROR", "algo falló")
        # Then
        envelope = _parse_stdout(buf)
        assert envelope["payload"]["status"] == "error"

    def test_should_include_error_message_in_payload(self, monkeypatch):
        # Given
        buf = io.BytesIO()
        monkeypatch.setattr(sys, "stdout", _fake_stdout(buf))
        # When
        write_error("ERROR", "timeout en conexión")
        # Then
        envelope = _parse_stdout(buf)
        assert "timeout en conexión" in envelope["payload"]["message"]

    def test_should_set_message_type_from_argument(self, monkeypatch):
        # Given
        buf = io.BytesIO()
        monkeypatch.setattr(sys, "stdout", _fake_stdout(buf))
        # When
        write_error("BACKTEST_ERROR", "fallo")
        # Then
        envelope = _parse_stdout(buf)
        assert envelope["message_type"] == "BACKTEST_ERROR"


def test_write_response_sale_limpio_si_java_cerro_el_pipe(monkeypatch):
    import os
    import sys
    import types

    import ipc_protocol
    import pytest

    class _PipeRoto:
        def write(self, _):
            raise BrokenPipeError

        def flush(self):
            raise BrokenPipeError

    monkeypatch.setattr(sys, "stdout", types.SimpleNamespace(buffer=_PipeRoto(), fileno=lambda: 1))
    redirigido = []
    monkeypatch.setattr(os, "open", lambda *a, **k: 99)
    monkeypatch.setattr(os, "dup2", lambda src, dst: redirigido.append((src, dst)))

    with pytest.raises(SystemExit) as salida:
        ipc_protocol.write_response("X", {})

    assert salida.value.code == 0 and redirigido == [(99, 1)]
