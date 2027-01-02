# Protocolo IPC Java ↔ Python

CryptoApp usa **dos canales** de comunicación entre el backend Java y los
engines Python. No son el mismo protocolo — este documento fija el contrato de
cada uno para evitar la confusión de que "todo es MessagePack binario".

## Canal 1 — Request/Response (batch): MessagePack framed

Usado por: `fetch` (solo respuesta), `indicators`, `backtest`, `train`,
`optimize`, los datos externos, y el envío de configuración inicial a los engines RT.

Formato de cada mensaje, en ambos sentidos:

```
[4 bytes big-endian: longitud del cuerpo] [cuerpo: envelope MessagePack]
```

El envelope es un objeto con:

| Campo | Tipo | Descripción |
| --- | --- | --- |
| `protocol_version` | str | `"1.0"` |
| `message_type` | str | p.ej. `BACKTEST_REQUEST`, `TRAIN_RESPONSE`, `ERROR` |
| `correlation_id` | str | UUID por mensaje |
| `payload` | objeto | datos del mensaje |

- **Java escribe** con `IpcMessagePackCodec.writeEnvelope(...)`.
- **Python lee** con `ipc_protocol.read_request_payload()` y **responde** con
  `ipc_protocol.write_response(...)` / `write_error(...)`.
- `read_request_payload()` lee **un solo frame**. En los engines RT, stdin queda abierto tras la configuración para los avisos.

**Contrato estricto (v1):** `read_request_payload()` acepta **únicamente** frames
MessagePack válidos. Rechaza con `ValueError` cualquier otra forma (JSON plano,
msgpack sin frame, frame truncado, longitud inválida, envelope sin `payload`,
versión no soportada). No hay rutas legacy.

### Avisos a los engines RT (`RT_POSITION`, `RT_EXTERNAL`)

Java los manda por el stdin del motor en marcha. No tienen respuesta. Un hilo (`listen_java_messages`) los distingue por
`message_type`; un tipo desconocido se registra y se ignora.

`RT_POSITION` dice lo que de verdad hay abierto en una moneda:

```
{"symbol": "BTCUSDT",
 "position": {"stop": 95.0, "take_profit": 110.0, "side": "LONG"} | null,
 "stopped_at": ms UTC del último stop u objetivo | null}
```

Se guarda el último de cada moneda; el motor lo aplica al llegar el siguiente mensaje de Binance. La configuración inicial lleva
lo mismo en `open_positions` y `last_stops` (`{moneda: ms UTC}`). Uno ilegible deja al motor sin escuchar más avisos.

`RT_EXTERNAL` trae datos externos nuevos, que se **añaden** a los que el motor ya tenía y valen desde la siguiente evaluación:

```
{"external_data": {"nombre": [...], "moneda": ["BTC" | "", ...], "fecha": ["YYYY-MM-DD", ...],
                   "valor": [...], "visto_en": [ms UTC, ...]}}
```

Son cinco listas del mismo largo. La configuración inicial lleva la misma clave `external_data` (puede faltar o venir vacía).
Un `RT_EXTERNAL` roto se registra y se descarta; se sigue escuchando.

### Datos externos (`engine_external.py`)

Petición `EXTERNAL_DATA_REQUEST`: `{"tipo": "series", "desde": "2017-01-01", "hasta": "2026-12-29"}` o `{"tipo": "titulares"}`.

Respuesta `EXTERNAL_DATA_RESPONSE`:

```
{"status": "success",
 "valores":   [[nombre, moneda, "YYYY-MM-DD", valor]],
 "titulares": [[fuente, id_origen, publicado_ms, texto, respuestas]],
 "errores":   {fuente: motivo}}
```

Una fuente que falla va en `errores` y lo demás vale. Si falla el motor entero, `status: "error"` y salida 1.
La primera descarga de series ocupa varios MB.

## Canal 2 — Señales en tiempo real (streaming): NDJSON por líneas

Usado por: `engine_rt.py` y `engine_ai_rt.py` para emitir señales a Java.

Este canal **no** es MessagePack: es texto delimitado por líneas (NDJSON) sobre
**stdout**, una línea por mensaje:

```
PREFIJO\t<JSON>
```

| Prefijo | Significado | Definición |
| --- | --- | --- |
| `SIGNAL\t` | Señal de trading (BUY/SELL) | `shared_utils.build_signal_line()` |
| `HEARTBEAT\t` | Liveness cada 15 s | `shared_utils.build_heartbeat_line()` |

El latido es `{"type": "heartbeat", "watched_until": {moneda: ms UTC}, "sin_externos": ["funding"]}`. `sin_externos` son las
series de la estrategia que en ese momento no tienen dato válido en alguna de sus monedas (vacía si no falta ninguna o no usa
ninguna). Sin dato no se abren posiciones; las salidas por señal (salvo con modelo, que no predice), stop y objetivo siguen.

- **Python emite** con `build_signal_line(signal)` (fuente única del formato).
- **Java parsea** línea a línea con `SignalProtocolParser.parseLineaLog(...)`.
- Los **logs** de Python van a **stderr**, nunca a stdout, para no contaminar
  este canal.

### ¿Por qué NDJSON y no MessagePack aquí?

Decisión deliberada: el canal RT es un flujo continuo orientado a líneas donde
el salto de línea ya actúa como framing natural, es trivial de depurar (legible)
y de parsear incrementalmente. Mantenerlo en NDJSON es más simple que framear
MessagePack sobre un stream de larga duración. La configuración inicial del
engine RT y los avisos de posición sí llegan por el Canal 1 (framed MessagePack).
