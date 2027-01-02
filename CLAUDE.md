# CLAUDE.md

Guía de trabajo para Claude Code en CryptoApp. Todo lo aquí descrito está verificado
contra el código real de `main`.

> **Fuente de verdad:** este archivo y el código. `.github/copilot-instructions.md` se ha
> reducido a un puntero a este documento precisamente para que no vuelvan a divergir; los
> `.github/agents/*.agent.md` que describían la arquitectura antigua (TSV, `pandas-ta`, PyTorch,
> `poblar_indicadores`, `engine_paper_trade.py`) se eliminaron y sus equivalentes correctos
> viven en `.claude/agents/`.

## Forma de trabajar (obligatoria para cualquier cambio)

El usuario decide; la sesión principal analiza, organiza y revisa; los agentes escriben el código. En este orden, sin saltarse
pasos (en un cambio pequeño, el spec y el plan son de pocas líneas):

1. **Analizar** la petición o el fallo en el código real. Un fallo se reproduce o se confirma leyendo antes de darlo por cierto.
2. **Preguntar.** Toda decisión de comportamiento, alcance o riesgo la toma el usuario: opciones concretas, qué implica cada una
   y cuál se recomienda. No se pregunta lo que ya está decidido en este documento o se puede comprobar en el código.
3. **Spec** con superpowers (`brainstorming`), con las decisiones tomadas. No se sigue hasta que el usuario lo aprueba.
4. **Plan** con superpowers (`writing-plans`): tareas independientes, cada una con sus ficheros, el test que debe fallar antes y
   cuándo está terminada.
5. **Agentes** que ejecutan las tareas (`subagent-driven-development`), con Sonnet y no con Opus. Dos agentes no tocan a la vez los
   mismos ficheros. Código legible antes que corto.
6. **Revisión** de cada cambio por la sesión principal con ponytail (`ponytail-review`): errores y formas de optimizar y simplificar.
   Lo que no pasa vuelve al agente. El informe de un agente no es una prueba: se lee el diff y se pasan los tests.
7. **Integrar** en la épica con todo en verde y contar qué cambió y qué no se ha comprobado. PR, fusión y despliegue, solo si los pide.

Las consultas que no cambian nada no pasan por aquí. Specs y planes van en `docs/superpowers/` y no se versionan.

## Qué es el proyecto

Plataforma de trading algorítmico sobre cripto (TFG, Universidad de Murcia). Java orquesta
(CLI, sesión, persistencia, contabilidad, ciclo de vida de procesos); Python calcula
(fetch, indicadores, backtest, entrenamiento, optimización, inferencia RT). Paper trading
únicamente — nunca dinero real.

## Stack real

| Capa | Tecnología |
|---|---|
| Backend | Java 21, Spring Boot 3.3.5, Maven, Lombok |
| CLI | Implementación propia en `interfaces/cli/` — **no** es Spring Shell |
| Persistencia | Spring Data JPA + MySQL 8; H2 en tests; `JdbcTemplate` para inserciones masivas de velas |
| Esquema | **Flyway** (`src/main/resources/db/migration`); Hibernate en `ddl-auto=validate` |
| Validación de datos | pandera (contratos OHLCV), hypothesis (tests de propiedades) |
| IPC | `msgpack-core` + `jackson-dataformat-msgpack` (Java) ↔ `msgpack` (Python) |
| Analítica | pandas, numpy, **`ta`** (no `pandas-ta`), scikit-learn, xgboost, lightgbm |
| Deep learning | **TensorFlow/Keras** (no PyTorch) |
| Optimización | Optuna |
| Calidad | Checkstyle + PMD (Java); ruff + mypy + pytest (Python) |

## Estructura

```
code/backendBotTrading/src/main/java/com/bottrading/
  ├── {market,trading,training,strategy,wallet,user,backtesting}/   # dominios hexagonales
  │     └── {application,domain,infrastructure}/
  ├── interfaces/cli/commands/    # comandos de la CLI
  ├── config/  shared/
  └── resources/db/migration/   # migraciones Flyway — fuente del esquema
code/scripts/       # engines Python (entrypoints invocados por Java)
code/scripts/tests/ # suite pytest de los engines
code/strategies/    # BaseStrategy.py + estrategias concretas
code/ideas/         # ideas para el banco de pruebas (banco.py)
.github/workflows/  # CI
ruff.toml mypy.ini  # configuración de calidad Python
models/ results/ logs/   # artefactos generados — no versionar
```

Cada dominio sigue arquitectura hexagonal: `domain` no depende de `infrastructure`.

## Comandos

```bash
# Backend
cd code/backendBotTrading && mvn spring-boot:run
mvn test          # JUnit + H2 (904 tests)
mvn verify        # incluye Checkstyle y PMD

# Python
pytest code/scripts/tests -q   # 765 tests
ruff check code/               # config en ruff.toml
mypy code/scripts              # config en mypy.ini

# MCP (Rust)
cd code/mcp && cargo test && cargo clippy --all-targets -- -D warnings && cargo fmt --check
```

Estas comprobaciones corren solas en cada PR y en cada push a `main` y a `prod`
(`.github/workflows/ci.yml`), más dos jobs: uno valida las migraciones contra MySQL 8 real y otro construye la imagen Docker.
La auditoría de dependencias (Java contra OSV con `.github/scripts/osv_audit.py` + `pip-audit`) va aparte en
`security-audit.yml`, semanal y bajo demanda: está fuera de `mvn verify` a propósito porque son APIs externas
intermitentes y no deben tumbar un PR. Los avisos Java aceptados, con su motivo, viven en `.github/osv-ignore.txt`.
`ruff` está **fijado a una versión concreta** en `requirements.txt`: su conjunto de reglas por
defecto cambia entre versiones, y sin fijarlo el CI aplicaría un criterio distinto al local.

El intérprete se resuelve según el SO (`AppConstants.resolveDefaultPythonExecutable`):
`.venv/Scripts/python.exe` en Windows, `.venv/bin/python3` en POSIX. Override:
`CRYPTOAPP_PYTHON`.

## Despliegue (Docker, Raspberry Pi 5)

`deploy/` tiene la imagen única (Java + motores Python), el `docker-compose.yml` con MySQL 8 y la guía
(`deploy/README.md`). Decisiones que no deben deshacerse: ningún puerto publicado; la app usa un usuario de MySQL con
permisos solo sobre `bottradingdb`; la clave de firma de modelos entra como secreto de Docker; los modelos son un
volumen (se entrenan en el PC) y las estrategias van dentro de la imagen; las dependencias Python se instalan de
`deploy/requirements.lock` (con hashes, solo ruedas; se regenera con `deploy/lock-requirements.sh` y un test vigila que
siga a `requirements.txt`). TensorFlow no va en la imagen (no hay rueda de la versión fijada para arm64) y
`PythonEnvironmentValidator` solo avisa si falta. En la Pi se despliega `prod` (cómo actualizar y volver atrás, en la guía).

- Los secretos (tokens, clave de modelos y `secrets/exchange.properties`) tienen que existir y ser del uid 1000, aunque estén
  vacíos: si falta uno, Docker no crea el contenedor. El de claves vacío es "sin exchange", y el modo real va con tope 0.
- `copia-bd.sh` guarda en `CRYPTOAPP_BACKUP_DIR` y se niega a escribir en el mismo disco que `deploy/`. Deja
  `data/logs/ultima-copia`; `/status` da `ultimaCopia` y `copiaAtrasada` (más de 48 h), sin cambiar `status`.
- Todo tiene tope: la consola (Docker, 3×10 MB) y los ficheros de `logs/`. Sin memoria, la JVM sale y Docker la reinicia.

Probado en x86 con la pila completa (registro, login, `fetch` por el motor Python, parada y reinicio con datos; Flyway V19, los
datos externos, y la copia y su restauración);
arm64 no se ha podido ejecutar todavía.

**Reanudación en el arranque** (`CRYPTOAPP_AUTORESUME`, apagada por defecto y activa en el compose): la columna
`instancia_estrategia.reanudar_al_arrancar` se marca al activar o reanudar y se limpia al pausar a mano (`detenerEstrategia`);
el apagado de la aplicación (`pausarPorApagado`) pausa sin limpiarla. Al arrancar, tras reconciliar las ACTIVA huérfanas
(caída brusca), `reanudarMarcadas` reanuda las DETENIDA marcadas, y una que falla no impide las demás: se reintenta cada 5
minutos (`StrategyLifecycleHooks`) y mientras tanto `/health` da DOWN. Probado en Docker con `docker stop` y con SIGKILL.

## API y MCP (`interfaces/api/`, `code/mcp/`)

JSON, para la UI, el móvil y el MCP (tabla en `deploy/README.md`). Consultas (`ApiController`, solo `GET`):
`/api/v1/{health,status,strategies,strategies/{id}/positions|pnl|ledger,wallets,catalog,jobs,external}`. Control
(`ApiControlController`): `POST /users`, `/wallets`, `/strategies`, `/strategies/{id}/stop|start|terminate`,
`/jobs/{fetch,backtest,train,optimize}`, `/jobs/{id}/cancel`. Decisiones que no deben deshacerse:

- **Apagada por defecto** (`spring.main.web-application-type=none`: la CLI y los tests no abren puerto); se habilita con
  `SPRING_MAIN_WEBAPPLICATIONTYPE=servlet` y entonces `CRYPTOAPP_API_TOKEN` (32+ caracteres) es obligatorio, sin él no arranca.
- **Dos tokens.** El de consulta solo sirve para `GET`; para todo lo demás hace falta `CRYPTOAPP_API_CONTROL_TOKEN` (32+ y
  distinto; sin él no se puede operar). Todo exige `Authorization: Bearer` salvo `/health` (solo UP/DOWN, 503).
  Es DOWN si falla la base de datos, si una estrategia ACTIVA no tiene proceso o lleva más de 5 minutos sin datos de alguna
  moneda, o si una que debía reanudarse sola no ha arrancado; `/status` dice cuál (`sinProceso`, `sinDatos`, `sinArrancar`). Con cualquiera se ve todo, de todos los usuarios.
- **Fuera de la API a propósito:** el modo real.
- **Errores** (`ApiErrorHandler`): todos son `{"error": "..."}`. Validación 400, Binance o el exchange 503, ejecución 500 con su
  texto y el resto 500 genérico; nunca rutas, SQL ni trazas. El motivo de un trabajo FALLIDO pasa por el mismo filtro.
- **Trabajos largos** (`ApiJobService`): se encolan y van de uno en uno, para no quitarle la máquina a las estrategias en
  marcha. `fetch` usa `fetchIncremental`, que no borra velas (el `fetch` de la CLI sí borra antes de descargar).
- La contraseña de un usuario creado por el MCP la genera el propio MCP en un fichero 0600: no debe pasar por el modelo.
- Escucha en loopback, y en Docker el puerto solo se publica en `127.0.0.1`.
- Las comprobaciones de `ApiControlService.lanzar` son las del comando `trade`: si cambia una, cambia la otra.

`code/mcp` es un servidor MCP (stdio, Rust, `rmcp`) que solo traduce herramientas a esa API. Lee el token de un fichero
(`CRYPTOAPP_API_TOKEN_FILE` o `CRYPTOAPP_API_CONTROL_TOKEN_FILE`); sin el de control no ofrece las herramientas de operar. No
des el de control a un agente que lea contenido de terceros. Un `POST` sin respuesta puede haberse aplicado: consulta antes de
repetirlo. stdout es el protocolo: los avisos van a stderr.

## Esquema de base de datos

Lo versiona **Flyway**, no `ddl-auto=update`. La baseline vive en
`src/main/resources/db/migration/V1__baseline_schema.sql`; las migraciones son la única fuente de verdad del esquema.

Al añadir o cambiar un campo de una entidad, crea una migración `V<n>__descripcion.sql`.
`SchemaMigrationValidationTest` falla si entidades y migraciones divergen — los tests
unitarios no pueden detectarlo porque generan el esquema desde las propias entidades.

```bash
mvn test -Dtest=SchemaMigrationValidationTest        # entidades vs migraciones (H2/MySQL mode)
mvn test -Dtest=EntitySchemaDumpTest -Ddump.schema=true   # volcar esquema de entidades
```

Los tests con `@SpringBootTest` **se cuelgan**: `AppBot` implementa `CommandLineRunner`
y arranca la CLI interactiva. Usa `@DataJpaTest` para tests de persistencia.

## Contrato IPC (crítico)

Dos protocolos coexisten y **no deben mezclarse**:

**1. Request/response — MessagePack con framing.** Usado por fetch, indicators, backtest,
train, optimize, predict. Sobre stdin/stdout binario:

```
[4 bytes big-endian = longitud del body][body msgpack]
```

El body es un envelope con exactamente estas claves:
```python
{"protocol_version": "1.0", "message_type": <IpcMessageType>, "correlation_id": <uuid>, "payload": {...}}
```

`message_type` debe existir en `IpcMessageType.java`. Java: `IpcMessagePackCodec`.
Python: `ipc_protocol.py` (`read_request_payload`, `write_response`, `write_error`).

**2. Tiempo real — líneas de texto en stdout.** Usado por `engine_rt.py` / `engine_ai_rt.py`:

| Línea | Significado |
|---|---|
| `SIGNAL\t<json>` | Señal de trading → parseada a `SignalDTO` |
| `HEARTBEAT\t{"type":"heartbeat","watched_until":{"BTCUSDT":<ms>},"sin_externos":["funding"]}` | Liveness (watchdog de inactividad), hasta qué hora se ha vigilado cada moneda y qué datos externos faltan (solo si falta alguno) |
| cualquier otra | Log, se registra como `PYLOG` |

Parser: `SignalProtocolParser.java`. JSON malformado se ignora, no aborta la sesión.

**Avisos al motor (`RT_POSITION`).** La configuración llega a los motores RT por stdin con el framing del protocolo 1, y ese
stdin **queda abierto**: por él Java manda `{"symbol", "position": {"stop","take_profit","side"} | null, "stopped_at": <ms> | null}`.
El motor apunta su señal al emitirla y se corrige con el aviso (`PositionTracker.sync`). Lo que no debe deshacerse:
- `SignalRouter` avisa tras cada señal procesada, también rechazada o ignorada, y `RealTradingService.vigilar` cuando el repaso cierra
  una posición o pide su salida, siempre fuera de su cerrojo. Publican `PosicionCambiada`; escribe solo `StrategyRuntimeCoordinator`.
- La configuración y los avisos comparten el bloqueo de la ejecución: ninguno se adelanta ni se pierde al arrancar.
- Una compra que falla no se reintenta, pero su aviso sí, en cada latido hasta que la base responda.
- Una posición real que ya se está vendiendo cuenta como cerrada para el motor.
- El segundo aviso es `RT_EXTERNAL` (`{"external_data": {…}}`): filas nuevas de los datos externos, que se suman a las de la configuración.
  Va en un hilo por motor para que uno atascado no retenga la descarga, y el watchdog se lanza **antes** de enviar la configuración:
  con el histórico externo no cabe en el buffer del pipe y un motor que no lea la dejaría bloqueada.
- Los motores leen stdin sin buffer (`open_raw_stdin`): con el normal, un hilo bloqueado leyendo aborta Python al salir.

Reglas: **siempre** `flush=True` al emitir; nunca escribir texto suelto en stdout dentro de
un engine con framing (corrompe el frame); los logs van a stderr vía `setup_engine_logging()`.

## Contrato de estrategias

`code/strategies/BaseStrategy.py` — abstractos obligatorios:

```python
populate_indicators(df) -> pd.DataFrame   # añade columnas; no elimines filas
should_buy(row: dict) -> bool             # evalúa UNA vela
should_sell(row: dict) -> bool
get_stop_loss(entry_price, row) -> float
get_take_profit(entry_price, row) -> float
```

Concretos ya provistos (sobreescribibles): `get_warmup_period()`, `should_close()`,
`get_feature_columns()`, `get_label()`.

Puntos que suelen malinterpretarse:
- `WARMUP_PERIOD` y `LABEL_RETURN_THRESHOLD` son atributos de clase; ajústalos al timeframe.
- `get_label()` es **forward-looking a propósito** (usa la vela `t+1`). No lo redefinas a
  partir de `should_buy`/`should_sell`: el modelo memorizaría la regla (F1 ≈ 99% sin valor real).
- El capital usa `Decimal`, no `float`.
- `get_stop_loss` es **obligatorio y válido** (positivo y por debajo de la entrada): de él sale el tamaño
  de la posición. Una señal de compra sin stop válido se descarta, no se opera con tamaño fijo.
- `EXTERNAL_DATA = ("miedo_codicia", "funding")` pide datos externos: el motor pone las columnas `ext_<nombre>` antes de
  `populate_indicators` (ver «Datos externos»). Entran solas en las features del modelo, salvo que la estrategia escriba su propia lista en
  `get_feature_columns`: entonces hay que añadirlas a mano.
- Las features de contexto (ATR, ROC, Bollinger) alimentan al modelo aunque no las use
  `should_buy` — dan señales ortogonales.

Estrategias incluidas: `StressTestStrategy` (solo para probar la app) y `BreakoutStrategy` (ruptura de máximos, **solo
con `-tf 12h`**: sus periodos van en velas). La segunda se eligió con datos hasta 2024; 2025-2026 ya se usó como examen
único (0 % de media, frente a -56 % de mantener), así que no la ajustes mirando ese tramo: se valida con paper trading.
Ojo: `should_close` solo lo aplica el backtest, el motor en vivo no; con un stop que cambie en cada vela darían distinto.

## Gestión de riesgo (backtest y vivo, mismas reglas)

Como en una plataforma de trading: **`risk_per_trade` es lo que se pierde si salta el stop**, no el tamaño de la
posición (rango válido 0 < r ≤ 0,10). Implementado en `scripts/risk_management.py` (Python) y
`trading/domain/RiskRules.java` + `ExecutionCosts.java` (Java); los dos lados deben decir lo mismo.

- Tamaño: `unidades = equity × risk_per_trade / (entrada − stop)`, con tope del 25 % del equity por posición
  y sin superar el capital reservado (spot, sin apalancamiento). `equity` = reservado + comprometido.
- Riesgo abierto total (`riesgo_abierto`, en **dinero**) ≤ 6 % del equity; si una compra lo supera se rechaza.
- Costes: 0,05 % de slippage en órdenes a mercado y stops, y la comisión por lado del exchange simulado; el objetivo es una
  orden límite (sin slippage, misma comisión). El PnL es neto de ambos, y el riesgo por operación no los incluye.
- Las tarifas viven solo en `ExchangeSimulado` (Java): `bit2me` 0,60 % (por defecto), `bitvavo` 0,25 %, `binance` 0,10 %. Cada
  estrategia guarda la suya (`exchange_simulado`) y al backtest se le manda como `fee_rate`; entrenar, optimizar y el banco usan
  `DEFAULT_FEE_RATE` (Python), que debe ser la de por defecto. Una estrategia real no la usa: paga la de su exchange.
- Stop y objetivo se ejecutan con el rango de la vela (`low`/`high`), no solo con el cierre; si una vela toca los dos
  gana el stop. En vivo los vigila el motor Python en cada mensaje del stream (`PositionTracker`) y emite un `SELL`
  con `reason` `STOP` u `TARGET`. Java le pasa las posiciones abiertas (`open_positions`) y la
  hora del último stop u objetivo de cada moneda (`last_stops`) al (re)arrancar.
  El stop salta también por un pico nuevo del `high`/`low` entre dos mensajes (sale al precio del stop); el objetivo, solo con
  el precio actual. En real los picos no se miran.
- Backtest de cartera (`run_portfolio`): las monedas se simulan juntas, con un solo capital y el mismo límite de riesgo que en vivo. En cada
  instante van primero los stops y objetivos de todas y después las decisiones al cierre, en el orden en que se piden las monedas (en vivo depende
  de qué mensaje llega antes). `run_backtest` y `run_backtest_with_predictions` son la cartera de una moneda: hay un solo bucle, `_simulate`.
  La respuesta trae `cartera` (por año y frente a comprar y mantener) y `stats`, lo que aporta cada moneda. `desde`/`hasta` recortan después
  de calcular los indicadores.
- La estrategia se evalúa solo al cierre de la vela. `trade` no tiene `-signal`; la columna `signal_mode` queda sin uso para
  poder volver a la versión anterior.
- No puede haber dos veces sin terminar la misma estrategia, modelo y temporalidad en una wallet con alguna moneda en común. Se
  comprueba en el alta, en `READ_COMMITTED` y tras bloquear la wallet; no añadas ahí `@Lock` sobre otras instancias. Un `stop` o
  `term` durante el arranque deja la estrategia sin proceso.
- Tras un stop o un objetivo no se vuelve a entrar en esa misma vela: `stopped_i` en `_EstadoMoneda` (backtest) y
  `PositionTracker.actions` (los dos motores RT), también si la salida se detecta al reconectar, la hizo el exchange o la app se
  reinició en esa vela. En la siguiente sí. Una compra rechazada o anulada se vuelve a valorar al cerrar la vela siguiente.
- `posicion.motivo_cierre` (`MotivoCierre`: SIGNAL, STOP, TARGET, TERMINATED, CANCELLED; nulo en las anteriores a la V19). En real se
  apunta al pedir la salida, y `fecha_cierre` es la hora que da el exchange.
- Ejecución en backtest: `execution` `market` (por defecto) o `limit` (orden pasiva al cierre, vive una vela, se llena solo si el precio la atraviesa; sin slippage). Medido en BTC/ETH/SOL con tendencia long-only: en 4h la orden límite rinde menos que mercado (se pierden las entradas que se escapan). No hay modo límite en vivo.
- Un fallo técnico nunca vende ni termina una estrategia: si el motor se cae o se cierra solo, se reinicia sin límite (espera de
  5 s, doblando hasta 5 min). Solo la termina el usuario.
- Terminar una estrategia cierra lo abierto a mercado, con los mismos
  costes (`PaperTradingService.liquidar`). Si Binance no da el precio, falla y no cambia nada: nunca se inventa un resultado.
- Una señal cuenta como aplicada solo cuando su transacción se ha confirmado. Si falla, se reintentan las salidas (`SELL`,
  `COVER`) y nunca las entradas: abrirían tarde y al precio antiguo. La cola vive en memoria a propósito: tras un reinicio
  el motor recibe las posiciones abiertas y vuelve a vigilarlas (la tabla `senal_fallida_pendiente` ya no se usa).
- `start -all`, `stop -all` y `term -all` siguen con las demás si una falla y al final dicen cuáles; `term -all` incluye las
  pausadas.
- La señal `BUY` lleva `stop_loss` y `take_profit`; el `SELL`, `reason` (`SIGNAL`, `STOP`, `TARGET`).
- Cortos (simulados): una estrategia pone `allow_short = True` y define `should_short` / `should_cover` (y, si quiere,
  `get_short_stop_loss` / `get_short_take_profit`; por defecto simétricos). Señales `SHORT` (lleva stop por encima y
  objetivo por debajo) y `COVER`; `posicion.lado`. Mismo riesgo y tope del 25 % sobre el nocional, sin apalancamiento,
  liquidación ni funding; vende a mercado con slippage en contra. Un giro (cerrar un largo y abrir un corto en la
  misma vela) son dos señales seguidas. No se admiten con `execution="limit"`. En el modo IA, la predicción -1 abre
  el corto y la 1 lo cubre.
- **Modo real: escrito, apagado y sin probar con dinero.** `cryptoapp.real.max-euros` (`CRYPTOAPP_REAL_MAX_EUROS`) vale 0 y así ninguna
  estrategia real se crea ni arranca; encendido es el tope entre todas. Ni `trade -r` ni la API permiten lanzarla todavía. Falta que
  el usuario haga la orden real mínima, y avisos.
- **Orden real mínima:** `exchange probar` (`PruebaExchange`), solo en la CLI: compra, pone el stop, lo cancela y vende, con un tope de 10 €, y no
  depende de `max-euros`. Usa las mismas cuentas que `RealTradingService` (`unidadesRecibidas`, `comisionEnEuros`); no las dupliques. Nunca vende
  monedas que ya estuvieran en la cuenta ni reenvía una orden de respuesta perdida. Ninguno de los dos exchanges documenta si la comisión de
  una compra va aparte o incluida: solo lo dirá esa prueba.
- Cada orden real y su respuesta quedan en `app-general.logs`, sin cabeceras (ahí van la clave y la firma). Bit2Me caduca las órdenes, también el
  stop, a los 30 días; `vigilar` lo ve cancelado y pone otro.
- `SignalRouter` manda las señales de una estrategia `esReal` a `RealTradingService` y el resto a `PaperTradingService`; las reglas de
  tamaño son las mismas (`PaperTradingService.dimensionar`). Solo largos y pares `*EUR`. En real, precio, unidades y comisión son los del
  exchange. Lo que no debe deshacerse (`RealTradingServiceTest` lo comprueba con un exchange falso):
  - El id de cada orden se confirma en la base de datos **antes** de enviarla y nunca se habla con el exchange dentro de una transacción.
  - La compra se decide y se dimensiona con el precio del exchange en ese momento; si ya llegó al stop o al objetivo de la
    señal, o no hay precio, no se compra.
  - `avanzar` continúa una posición desde cualquier punto; `vigilar` lo repite cada 30 s, también con la estrategia en pausa.
  - El stop vive en el exchange. Para vender se cancela antes, y se mira si ya había saltado.
  - Una compra que falla se anula, no se reintenta a otro precio; una venta se reintenta hasta que sale. Solo se abandona
    un resto que no llega al mínimo del exchange: cuenta como perdido y las monedas se quedan allí.
  - Si el precio está por debajo del stop y no se ha vendido, `avanzar` vende a mercado (también en pausa).
  - Terminar una estrategia real la pausa antes de vender, para que no compre mientras tanto.
  - Al arrancar o reanudar se comparan euros, monedas y órdenes con el exchange; si no cuadran, la estrategia queda DETENIDA.
    Se tolera 0,01 EUR de menos.
  - Una comisión cobrada en una moneda que no es EUR ni la comprada (p. ej. B2M) no entra en el PnL; queda en el log.
  - Con `cryptoapp.real.max-perdida` (10 €) perdidos, la estrategia no vuelve a comprar.
- **El exchange lo decide el fichero de claves** (`CRYPTOAPP_EXCHANGE_FILE`, por defecto `~/.config/cryptoapp/exchange.properties`,
  0600: `exchange`, `key`, `secret`). Los dos adaptadores deben comportarse igual (`ExchangeTest` pasa los mismos casos a
  ambos). Una orden cuya respuesta se pierde se busca por su id, nunca se repite a ciegas. Diferencia que queda: el stop de
  Bit2Me vende con un límite un 5 % por debajo, porque no tiene stop a mercado.
- **Velas para operar en euros:** Binance en EUR (`BTCEUR`), no en USDT. Con la ruptura (2023-2026) las operaciones con
  velas de Binance EUR coinciden en un 91 % con las de Bitvavo EUR; con USDT, en un 76 %. Importa la moneda, no el exchange.

## Seguridad (decisiones que no deben deshacerse)

- **Modelos firmados.** `joblib.load` ejecuta código: `save_model` guarda un manifiesto con sha256, versiones de
  librerías y un HMAC; `load_model` rechaza lo que no esté firmado por esta instalación. La clave sale de
  `CRYPTOAPP_MODEL_KEY` o de `~/.config/cryptoapp/model.key` (0600, fuera de `models/`). Un modelo sin firma exige
  reentrenar, o `CRYPTOAPP_ALLOW_UNSIGNED_MODELS=1` si confías en el fichero. Un `.pkl` se comprueba y se carga de la misma
  lectura en memoria; Keras sigue por ruta.
- **Nombres a rutas.** Símbolo (`[A-Z0-9]{2,20}`), timeframe y nombre de modelo o estrategia se validan en la CLI
  (`CommandParser.esSimboloValido`) **y** en la frontera de cada engine (`require_symbol`, `require_timeframe`,
  `require_name`): acaban en nombres de fichero y URLs.
- **Dependencias.** Spring Boot se mantiene en una línea con soporte; `jackson-bom.version`, `log4j2.version` y `tomcat.version` del
  `pom.xml` van por delante del BOM solo para parches GHSA: quítalos cuando Boot gestione una versión igual o mayor.
  Antes de promocionar, consulta las versiones contra OSV (`api.osv.dev/v1/querybatch`). Riesgo aceptado: dos avisos de
  `spring-webmvc` 6.2 (SSE con fragmentos y `XsltView`) solo se corrigen en Spring 7; la API no usa ninguna de las dos
  funciones.

## Consistencia entre backtest y vivo

Un backtest solo vale si el motor en vivo hace lo mismo. Dos herramientas (desde `code/scripts`, sobre un CSV
de velas) lo comprueban antes de confiar en una estrategia:

- `consistency_check.py estrategia.py velas.csv`: compara indicadores, señales y stops con el histórico completo,
  con el prefijo (lookahead: usa el futuro) y con la ventana del buffer RT (un indicador que necesita más velas
  que el buffer sale NaN o distinto en vivo).
- `replay_check.py estrategia.py velas.csv`: pasa velas por `engine_rt.run_symbol` (el código real, con
  trayectoria de precios por vela) y compara las señales con las del backtest. Deduce el intervalo de la columna `timestamp`
  (las copias de `results/banco` la llaman `t`). Con un modelo (`ai_model`) hace lo
  mismo con `engine_ai_rt` contra el backtest con predicciones.
- `BacktestParityTest` (Java): seis operaciones (largo y corto; cierre por señal, stop y objetivo) dan en
  `PaperTradingService` el mismo PnL neto que `run_backtest`. Si cambian costes o dimensionado, regenera los
  valores esperados en los dos lados.

Regla de decisión de la IA (backtest = vivo): con un modelo de 3 clases, 1 abre un largo, -1 lo cierra (y abre un
corto si la estrategia los permite) y la predicción neutral no hace nada (también en las simulaciones de `train` y
`optimize`). Antes el backtest cerraba con cualquier
predicción distinta de 1. Un modelo binario compra con 1 y vende (o abre un corto) con 0, solo si la probabilidad es >= 0,52
(`BINARY_MIN_PROB`) o la sigmoide sale de su banda neutra; el SVM final se guarda sin `predict_proba` y decide sin umbral.
Todo esto lo decide una sola función, `model_loader.senales_del_modelo`, que usan el motor en vivo, el backtest y las
simulaciones de `train` y `optimize`: no dupliques la regla. Una vela con algún feature vacío o infinito no da señal en ningún
lado (el stop y el objetivo se siguen mirando).

Un modelo solo sirve para la moneda, la temporalidad y la estrategia con las que se entrenó, aunque se renombre: lo comprueban
`model_loader.load_model` (al cargar) y `PathConfig.motivoParaNoUsarModelo` (antes de lanzar o de encolar un backtest por la API).
Un modelo antiguo que no lo dice se acepta con un aviso.

El SVM y la regresión logística se guardan como `Pipeline` con su `StandardScaler`, ajustado solo con el train, así que
backtest y vivo escalan igual sin código aparte. Ojo al añadir otro modelo en `Pipeline`: los pesos de clase solo llegan
con el prefijo del paso (`_sample_weight_fit_kwargs`). Los árboles no necesitan escalado.

Evaluación: con 3 clases el F1 es **macro** (con el ponderado ganaba predecir siempre neutral); `train` y `optimize`
enseñan el F1 de test, el de train (sobreajuste) y el del baseline sin modelo (`baseline_f1`). Si el modelo no supera el
baseline, no se guarda: el anterior queda intacto y la respuesta dice por qué.
En la validación cruzada los pesos de clase salen solo del train de cada fold.
El SVM de `train` usa los mismos parámetros y el mismo tope de 12 000 filas que el de `optimize`. Si el motor de `train` u
`optimize` falla, responde con el motivo y sale con 1; Java lee esa respuesta.
El backtest carga las velas por columnas (`VelaRepositoryPort.cargarColumnas`, `JdbcTemplate` por páginas), no como entidades.
Toda moneda no probada va en `skipped_symbols`; si no se prueba ninguna, el backtest falla.
La nota de Optuna es 25 % F1 y 75 % Sharpe; con menos de 10 operaciones, la peor nota.
La ruptura da al modelo proporciones (distancias a sus máximos y mínimos y ATR en porcentaje), no precios.

Cada modelo entrenado deja en su `.metadata.json` un bloque `provenance` (git, momento, rango de datos, métricas).

El calentamiento (`get_warmup_period()`) es el mayor entre los atributos `*_PERIOD` y `WARMUP_PERIOD`, y el buffer RT es
`max(100, get_warmup_period())`. Una media exponencial necesita varias veces su periodo para coincidir con el backtest (un cruce
de EMA 20/50 con buffer 100 pierde entradas; con 300 no): pon `WARMUP_PERIOD` en consecuencia.

## Banco de pruebas

`python code/scripts/banco.py code/ideas/x.py [--desde 2021] [--hasta 2024] [--coste 0.003]` dice si una idea gana a la
ruptura año a año, con comisiones y sin mirar el futuro. Una idea es un fichero con una clase `Idea` (ejemplos en `code/ideas/`).
Las velas y los datos externos se guardan en `results/banco/`, y cada prueba deja una línea en `results/experimentos.csv`.

Límites:
- Solo ejecuta ideas de `code/ideas/`.
- No lee 2025 en adelante, y ese tope no se quita: ya se usó como examen. El examen limpio es el paper trading.
- Las 30 monedas se eligieron sabiendo cuáles eran grandes: los resultados salen algo optimistas.

## Datos externos

Miedo y codicia, visitas, funding, métricas on-chain, stablecoins, VIX, dólar y titulares (CoinDesk, Cointelegraph, /biz/).
`scripts/external_data.py` es el único que habla con las fuentes. La app los guarda en `dato_externo` y `titular` con
`CRYPTOAPP_EXTERNAL_DATA=true` (activado en el compose): las series a la 01:10 UTC y los titulares cada 4 horas. Se consultan con
`GET /api/v1/external` o la herramienta `datos_externos` del MCP. En el PC, sin esa variable, los pone al día cada `fetch`, entrenamiento u
optimización, como mucho una vez por hora; si una fuente falla se avisa y las velas se guardan igual.

Una estrategia los usa declarando `EXTERNAL_DATA` (en `external_data.RETRASO_DIAS` están los nombres). La regla de qué valor se ve en cada vela
es una sola, `external_features.py`, y la usan backtest, entrenamiento, optimización, motores en vivo y banco:
- El dato de un día vale desde que acaba su retraso más dos horas (la descarga es a las 01:10 UTC) y hasta 7 días después si no llega otro más nuevo.
- Sin un dato válido la estrategia **no abre posiciones** pero sí vende por su señal; un modelo no predice. Stop y objetivo se vigilan siempre.
  El backtest hace lo mismo y cuenta esas velas en `velas_sin_externos`.
- Si de una serie no hay ni un dato, backtest, entrenamiento y optimización fallan y piden `fetch`; en vivo la estrategia arranca sin
  comprar y `/status` lo dice en `sinExternos`, sin pasar a DOWN.
- Una serie mal escrita, o funding de una moneda que no lo tiene, se rechaza al lanzar, antes de reservar fondos.
- `replay_check.py` y `consistency_check.py` los reciben con `--externos datos.csv --symbol BTCUSDT`.

Decisiones que no deben deshacerse:
- Los métodos `@Scheduled` solo encargan la descarga a un hilo propio (`ExternalDataSchedule`). Spring tiene un solo hilo para
  todos, y de él dependen los reintentos de ventas y la reanudación de estrategias.
- Cada valor guarda cuándo se vio. Un dato corregido añade una fila; no se modifica ni se borra la anterior.
- El texto de los titulares lo escribe cualquiera: no sale por la API, el MCP ni los logs.
- Una fuente caída no afecta a las demás ni pone la app en DOWN.

- Cada serie, y en el funding cada moneda, se pide desde 10 días antes de su última fila, o desde 2017 si no tiene ninguna: una que falle
  la primera vez o un corte largo se rellenan solos. Nunca hay dos descargas a la vez.

## Conexión con Binance (REST y WebSocket)

El stream de velas de los dos motores RT lo lleva `rt_stream.kline_events`; el REST de velas recientes,
`shared_utils.fetch_recent_klines`. Qué hacen ante cada fallo (probado con un Binance falso, `tests/test_binance_faults.py`):

- **REST:** reintenta 3 veces red caída, timeouts, 5xx, 429/418 (respeta `Retry-After`) y cuerpos que no son JSON o no
  son una lista; un 4xx (símbolo inválido) falla a la primera. Más de 1000 velas se piden por páginas hacia atrás.
- **WebSocket:** reconecta siempre (1 s al principio, doblando hasta 5 min; se reinicia con datos válidos). Cubre el
  corte de las 24 h de Binance, cierres con error, cortes bruscos y servidor caído. Un stream conectado que no manda
  nada en 120 s se da por muerto y se reconecta siempre en 1 s: en un par con poco movimiento es normal (los de EUR lo
  hacen decenas de veces al día), no un fallo de red. JSON roto, mensajes que no son velas, velas incompletas y velas retrasadas se
  descartan sin reconectar.
- **Volver de un corte** (de red, del motor, de la aplicación o un `stop` a mano; decidido por el usuario: el paper hace lo que
  haría el dinero real). El motor lleva por moneda hasta qué hora ha vigilado el precio (`watched`), la manda en cada latido y
  Java la guarda en `vigilancia` (cada minuto y con cada señal) y se la devuelve al arrancar (`watched_until`). Al volver:
  1. **Stop:** se miran las velas de 1 minuto desde esa hora; si se tocó, sale a su precio con la hora de ese minuto (`occurred_at`), porque
     en real el stop vive en el exchange. Con `is_real` no se mira: lo dice el exchange.
  2. **Objetivo:** no se mira hacia atrás. Solo lo vigila la app, así que si se tocó y el precio volvió, se perdió.
  3. **Señal:** si cerró alguna vela sin verla (`lost_close`), se evalúa una vez con el precio actual; si no, se espera al cierre.

  Si el REST falla queda pendiente (`caught_up=False`): se reintenta cada 30 s, no se evalúa ni se sale por objetivo, la hora
  vigilada no avanza y a los 5 minutos la salud es DOWN.
- **Huecos dentro de una conexión:** si falta el cierre de la vela anterior (mensaje perdido o roto, o velas saltadas), se hace
  lo mismo sin reconectar: se resiembra el buffer por REST y se pone al día antes de evaluar.
- **Velocidad:** el histórico se baja con 10 peticiones a la vez (un año de 1m, unos 20 s). `rewriteBatchedStatements`, en
  `application.properties`, hace que cada lote vaya a MySQL en un solo `INSERT`: sin él son 10 000, con un fsync cada uno.
- **Java (`FetchService.fetchRange`, relleno de huecos de la base):** mismas reglas que el REST de Python — reintenta
  red caída, 429/418/5xx (con `Retry-After`, sin esperar más de 60 s) y cuerpos que no son la lista de velas; un 4xx
  falla a la primera con el `code`/`msg` de Binance; una fila rota es un `DataFetchException` y lo ya descargado se
  guarda. La vela en curso no se guarda. Si lo guardado acaba antes de lo que pide `fetch -d N` o `--detect-gaps`, la
  descarga empieza en la última vela guardada, para no dejar un hueco. La URL se puede cambiar con `-Dcryptoapp.binance.klines-url` (un espejo, o el servidor falso de los tests).

## Reglas de código

**Python** — `flush=True` siempre en stdout; logs a stderr; `.itertuples()` nunca
`.iterrows()`; sin lookahead bias (para la señal en `t` solo datos hasta `t`); NaN en
OHLCV es dato corrupto → error explícito, pero NaN inicial de un indicador con ventana
es esperado; claves API solo por entorno; `time.monotonic()` para medir duraciones
(`datetime.now()` es sensible a ajustes de reloj) y `datetime.now(UTC)` cuando la marca
temporal se guarda o se muestra; los campos obligatorios del payload IPC se validan en la
frontera del engine, no se dejan caer como `None` hasta el fondo.

**Java** — `BigDecimal` para todo lo financiero, nunca `double`; inyección por constructor
con campos `final`, nunca `@Autowired` en campo; `Instant.ofEpochMilli()` para timestamps
de Binance (epoch ms, UTC); virtual threads para I/O (`Executors.newVirtualThreadPerTaskExecutor()`);
`JdbcTemplate.batchUpdate()` para velas, JPA solo para entidades de bajo volumen.

## Ramas

Modelo estándar (detalle completo en `CONTRIBUTING.md`):

```
main → epic/<tema> → fix|feat/<nº-issue>-<slug> → epic/<tema> → prod
```

Una rama por issue, con su número delante; vuelve a la épica con `--no-ff`; la épica se verifica
**entera** antes de promocionar a `prod`. Nunca se commitea directo a `main` ni a `prod`.

El motivo de que exista la capa de integración: `fix/c4-durable-retry-queue` y `feat/calidad-y-ci`
estaban ambas en verde por separado y al juntarlas rompieron el build
(`Schema-validation: missing table [senal_fallida_pendiente]`), porque C4 añadió una entidad JPA
sin migración y el test que lo detecta venía en la otra rama.

**Toda entidad JPA nueva o modificada exige su migración** `V<n>__descripcion.sql`.

## Commits

Máximo dos líneas, formato `feat|fix|wip|docs|data|style|merge: <resumen>`.
**Nunca** añadas el trailer `Co-Authored-By: Claude` — se purgó del historial deliberadamente.
