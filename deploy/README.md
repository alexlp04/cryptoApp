# Despliegue en una Raspberry Pi 5 (Docker)

Una imagen con Java y los motores Python, más MySQL 8, orquestadas con `docker-compose.yml`. Los modelos se
entrenan en tu PC y se copian a la Pi; en la Pi solo corre el paper trading.

## Qué necesitas
- Raspberry Pi 5 (8 GB recomendado) con Raspberry Pi OS de 64 bits y Docker con el plugin Compose.
- **Un SSD** para `deploy/` en vez de la tarjeta SD: MySQL escribe sin parar y la SD se desgasta.
- La clave de firma de modelos de tu PC (`~/.config/cryptoapp/model.key`). Sin ella la Pi rechaza tus modelos.

## Primera puesta en marcha
```bash
git clone -b prod https://github.com/alexlp04/cryptoApp.git && cd cryptoApp/deploy
cp env-example .env && nano .env                    # contraseñas largas y distintas, y la carpeta de las copias
mkdir -p secrets data/models data/results data/logs
cp /ruta/a/model.key secrets/model.key && chmod 600 secrets/model.key
openssl rand -hex 32 > secrets/api.token && chmod 600 secrets/api.token     # token de consulta de la API
openssl rand -hex 32 > secrets/api-control.token && chmod 600 secrets/api-control.token  # token para operar
touch secrets/exchange.properties && chmod 600 secrets/exchange.properties       # claves del exchange; vacío = sin exchange
docker compose up -d --build
```
La primera construcción tarda (Maven y paquetes Python); las siguientes aprovechan la caché. El usuario del
contenedor es el uid 1000, el del primer usuario de Raspberry Pi OS: `data/` y los ficheros de `secrets/` deben ser suyos
(dentro del contenedor conservan el dueño y los permisos que tienen fuera). Todos tienen que existir, aunque estén vacíos:
si falta uno, `docker compose up` falla con `bind source path does not exist` y su ruta.

Para construir en el PC y no en la Pi: `docker buildx build --platform linux/arm64 -f deploy/Dockerfile -t cryptoapp .`
(necesita QEMU: `docker run --privileged --rm tonistiigi/binfmt --install arm64`) y pasar la imagen con
`docker save cryptoapp | ssh pi docker load`.

## Uso diario
| Qué | Cómo |
|---|---|
| Usar la CLI (crear usuario, wallet, estrategias) | `docker attach cryptoapp-app-1`; salir sin parar la app: `Ctrl-P` `Ctrl-Q` |
| Ver logs | `docker compose logs -f app` (las últimas 30 MB) y los ficheros de `data/logs/` |
| Llevar un modelo entrenado | copia el `.pkl` y su `.manifest.json` a `data/models/` (`rsync`/`scp`) |
| Desplegar una estrategia o cambios de código | las estrategias van dentro de la imagen: ver [Actualizar](#actualizar) |
| Parar | `docker compose stop`: pausa las estrategias activas con los fondos en reserva; al volver a arrancar se reanudan solas |
| Parar una estrategia de forma definitiva | `stop` en la CLI: no se reanuda sola; vuelve con `start` |
| Copia de la base | `./copia-bd.sh` (ver [Copias de seguridad](#copias-de-seguridad)) |

El contenedor se reinicia solo (`restart: unless-stopped`), también tras un corte de luz, y **las estrategias que estaban
en marcha se reanudan solas** al arrancar (`CRYPTOAPP_AUTORESUME`): tanto tras una parada ordenada como tras una caída
brusca (probado con `docker stop` y con `SIGKILL`). Las que pausaste a mano con `stop` se quedan pausadas. Una estrategia
que ya estaba parada antes de actualizar a esta versión no tiene la marca y no se reanuda sola.

## Actualizar
En la Pi se despliega la rama `prod`. Antes de tocar nada, haz una copia y apunta el commit que está en marcha:
```bash
cd ~/cryptoApp/deploy
./copia-bd.sh
git log -1 --oneline                        # apúntalo: es al que se vuelve si algo va mal
git fetch && git checkout prod && git pull
docker compose build
docker compose stop app
docker compose up -d
docker compose logs -f app                  # hasta ver que arranca y que las estrategias se reanudan
```
La app se para antes del `up` para que pause sus estrategias con la base aún en marcha: Docker puede apagar la base antes que la app.
Si usas el MCP, vuelve a compilarlo (ver [MCP](#mcp-operar-desde-claude)).

**Una sola vez, si vienes de una versión sin `secrets/exchange.properties`:**
- La copia previa se hace con el guion antiguo: `./copia-bd.sh /mnt/data`.
- Después del `git pull` y antes del `up`, crea el fichero de claves vacío:
  `touch secrets/exchange.properties && chmod 600 secrets/exchange.properties`. Sin él, `up` falla y la app se queda parada.
- Añade a `.env` la línea `CRYPTOAPP_BACKUP_DIR=/mnt/data/Copias/cryptoapp` (la carpeta donde ya están las copias) y quita
  `/mnt/data` de la línea del cron.
- Los logs archivados con el nombre antiguo (sin número, p. ej. `app-general.2026-12-01.logs`) ya no se borran solos.

**Si la app no arranca tras actualizar**, mira `docker compose logs app`. Los cambios de la base los aplica Flyway al arrancar. Si
una sentencia falla en MySQL (por ejemplo en `V18`), Flyway la apunta como fallida y no vuelve a arrancar hasta que arregles la
causa y borres esa fila (o ejecutes `flyway repair`). Las sentencias de `V18` se pueden repetir sin daño:
```bash
docker compose exec db sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot bottradingdb -e "DELETE FROM flyway_schema_history WHERE success = 0"'
docker compose restart app
```

### Volver a la versión anterior
Lo seguro es restaurar la copia hecha antes de actualizar, porque el esquema nuevo puede no servirle a la versión anterior.
**Se pierde lo ocurrido desde esa copia.** De `V19` a `V18` y de `V18` a `V14` o `V16` se puede volver sin restaurar: probado en x86 con
MySQL 8 y una estrategia en papel, que se reanudó.
```bash
docker compose stop app
git checkout <commit apuntado>
# aquí, restaura la copia: las órdenes de «Restaurar», SIN arrancar la app
docker compose build                        # construye la versión anterior
docker compose up -d
```
No uses `docker compose start app` antes del `build`: arrancaría la versión nueva sobre la base restaurada, que volvería a
cambiar el esquema y a reanudar las estrategias.
Para volver a actualizar más adelante: `git checkout prod`.

## Copias de seguridad
`copia-bd.sh` guarda la base en la carpeta `CRYPTOAPP_BACKUP_DIR` de `.env` y conserva las 30 últimas. La carpeta tiene que estar
en un disco distinto al de `deploy/`: si no lo está (o el disco está sin montar), o la copia sale incompleta, falla sin borrar
ninguna anterior. Para hacerla cada noche, sin `sudo`, con `crontab -e`:
```
30 3 * * * $HOME/cryptoApp/deploy/copia-bd.sh >> $HOME/cryptoApp/deploy/data/logs/copia-bd.log 2>&1
```
Cada copia correcta actualiza `data/logs/ultima-copia`. `/api/v1/status` (y la herramienta `estado` del MCP) da su fecha en
`ultimaCopia`, y `copiaAtrasada` si tiene más de 48 horas o no hay ninguna.

**Probar una copia** sin tocar los datos, en una base desechable:
```bash
sql() { docker compose exec -T db sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot "$@"' mysql "$@"; }
sql -e 'CREATE DATABASE prueba'
zcat /mnt/data/Copias/cryptoapp/bottradingdb-AAAA-MM-DD_HHMMSS.sql.gz | sql prueba
sql prueba -e 'SELECT MAX(installed_rank) AS migraciones FROM flyway_schema_history; SELECT COUNT(*) AS posiciones FROM posicion'
sql -e 'DROP DATABASE prueba'
```
**Restaurar** (borra los datos actuales y los sustituye por los de la copia):
```bash
docker compose stop app
sql() { docker compose exec -T db sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot "$@"' mysql "$@"; }
sql -e 'DROP DATABASE bottradingdb; CREATE DATABASE bottradingdb'
zcat /mnt/data/Copias/cryptoapp/bottradingdb-AAAA-MM-DD_HHMMSS.sql.gz | sql bottradingdb
```
Si solo restauras, sin cambiar de versión, arranca después la app con `docker compose start app`. Si estás volviendo a la versión
anterior, sigue con [sus pasos](#volver-a-la-versión-anterior).
La copia no incluye `.env`, `secrets/` ni los modelos: guárdalos aparte. Lleva los usuarios con su contraseña cifrada, así que
no la dejes en una carpeta compartida con más gente.

## Modo real
Está apagado (`CRYPTOAPP_REAL_MAX_EUROS=0`) y sin probar con dinero; ni la CLI ni la API dejan todavía lanzar una estrategia
real. Las claves del exchange van en `secrets/exchange.properties`, con permisos 0600 y sin permiso de retirada:
```
# bitvavo o bit2me
exchange=bitvavo
key=...
secret=...
```
Tras cambiarlo, `docker compose restart app`. El comando `exchange` de la CLI comprueba las claves sin operar. Si algún día
se enciende, `CRYPTOAPP_REAL_MAX_EUROS` en `.env` es el máximo entre todas las estrategias reales.

### Primera orden real
`exchange probar` comprueba el exchange con dinero de verdad: compra el mínimo (nunca más de 10 €), pone el stop, lo cancela y
vende. Cuesta las comisiones, unos céntimos. No hace falta encender el modo real, y solo se puede lanzar desde la consola.

1. **Crea la clave** en la web del exchange con permiso de lectura y de operar, **nunca de retirada**. Si la IP de casa no cambia,
   limita la clave a esa IP.
2. **Ten unos 10 € en la cuenta.** En Bit2Me hay que pasarlos del monedero normal a Pro, desde su web.
3. **Escribe las claves** en `secrets/exchange.properties` y reinicia la app con `docker compose restart app`.
4. **Entra en la consola** con `docker attach cryptoapp-app-1` y haz `login`. Con `exchange` ves si las claves funcionan y el saldo.
5. **Lanza la prueba** con `exchange probar`. Te enseña el importe y el coste; escribe `COMPRAR` para seguir o cualquier otra cosa para
   dejarlo. No cierres la consola hasta que termine: tarda unos segundos. Se sale con `Ctrl-P` `Ctrl-Q`.
6. **Mira el resultado.** Cada comprobación sale como `bien` o `REVISAR`, con lo que se esperaba y lo que salió. Con un `REVISAR`, no
   enciendas el modo real hasta saber por qué: lo que se envió y lo que contestó el exchange está en `data/logs/app-general.logs`, sin claves.
7. **Repite con el otro exchange**, si quieres compararlos: cambia el fichero y vuelve al paso 3.

Si algo queda a medias (se corta la red o la app), la prueba no continúa sola. Entra en la web del exchange, cancela el stop si sigue
abierto y vende lo comprado: los números de las órdenes salen en pantalla y en el log antes de enviarse.

En Bit2Me las órdenes caducan a los 30 días, también el stop. Con una estrategia real en marcha la app pone otro en unos 30 segundos, pero si la
Pi está apagada en ese momento la posición se queda sin stop hasta que vuelva.

## API
JSON, con `Authorization: Bearer <token>` (salvo `/health`). El token de consulta (`secrets/api.token`) solo sirve para los
`GET`; el de control (`secrets/api-control.token`), también para operar. Si ese fichero está vacío (`: > secrets/api-control.token`),
nadie puede operar por la API. Con cualquiera se ve todo, también las
estrategias de todos los usuarios de la instalación.

| Ruta | Qué devuelve |
|---|---|
| `/api/v1/health` | `{"status":"UP"}` o 503 `DOWN` (sin token) |
| `/api/v1/status` | estado, estrategias ACTIVAS y por qué es DOWN: sin proceso, monedas sin datos (5 min) o sin arrancar. `sinExternos`: datos externos que le faltan a cada una; mientras falten no compra, pero sigue UP |
| `/api/v1/strategies` | estrategias: estado, exchange simulado, capital, riesgo abierto, nº de posiciones abiertas |
| `/api/v1/strategies/{id}/positions?state=open\|closed&limit=100` | posiciones con lado, stop, objetivo, PnL y comisiones |
| `/api/v1/strategies/{id}/pnl` | resultado neto, ganadas/perdidas, comisiones y serie acumulada para la curva |
| `/api/v1/strategies/{id}/ledger?limit=100` | movimientos contables |
| `/api/v1/wallets` | wallets y saldos |
| `/api/v1/external` | datos externos: último valor de cada serie, cuántos titulares hay (sin su texto) y el error de cada fuente |

| `POST /api/v1/wallets` | crea una wallet de papel: `{"usuario","nombre","saldo"}` |
| `POST /api/v1/strategies` | lanza una estrategia en papel: `{"estrategia","modelo"?,"timeframe","simbolos","walletId","capital","riesgo","exchange"?}` |
| `POST /api/v1/strategies/{id}/stop` \| `/start` | la pausa o la reanuda |
| `POST /api/v1/strategies/{id}/terminate` | la termina y devuelve los fondos; cierra sus posiciones a mercado (503 sin cambiar nada si Binance no da el precio); no se puede deshacer |
| `POST /api/v1/users` | crea un usuario: `{"nombre","password"}` (12 caracteres o más) |
| `POST /api/v1/jobs/fetch` | baja las velas que falten y pone al día los datos externos: `{"simbolos","timeframe","dias"?}` |
| `POST /api/v1/jobs/backtest` | prueba las monedas juntas, con un solo capital: `{"estrategia","modelo"?,"timeframe","simbolos","capital"?,"riesgo","exchange"?,"desde"?,"hasta"?}` |
| `POST /api/v1/jobs/train` | `{"modelo","estrategia","timeframe","simbolo","dias"?,"hiperparametros"?}` |
| `POST /api/v1/jobs/optimize` | `{"modelo","estrategia","timeframe","simbolo","dias"?,"pruebas"?}` |
| `GET /api/v1/jobs` \| `/jobs/{id}` \| `POST /jobs/{id}/cancel` | estado y resultado de los trabajos, y cancelar uno |
| `GET /api/v1/catalog` | estrategias disponibles y modelos entrenados |

`exchange` es la comisión que se simula en cada compra o venta: `bit2me` (0,60 %, si no se dice otra), `bitvavo` (0,25 %) o `binance`
(0,10 %). `desde` y `hasta` son días AAAA-MM-DD, los dos incluidos.

Los trabajos (`jobs`) responden al momento con su id y van de uno en uno, para no quitarle la máquina a las estrategias en
marcha. La lista vive en memoria: se vacía al reiniciar la app, y un trabajo a medias se pierde. Entrenar en la Pi vale para
modelos pequeños; lo pesado, mejor en el PC. Las redes neuronales no funcionan en la Pi (la imagen no lleva TensorFlow).

Prueba: `curl -H "Authorization: Bearer $(cat secrets/api.token)" http://127.0.0.1:8080/api/v1/strategies`.
Fuera de Docker la API está apagada por defecto; se habilita con `SPRING_MAIN_WEBAPPLICATIONTYPE=servlet` y
`CRYPTOAPP_API_TOKEN` (32+ caracteres; sin él la aplicación no arranca).

### Datos externos
El compose activa `CRYPTOAPP_EXTERNAL_DATA`: la app guarda cada noche (01:10 UTC) miedo y codicia, funding, VIX y el resto de
series, y los titulares cada 4 horas. La primera descarga empieza a los 3 minutos de arrancar y trae desde 2017.
Las estrategias que los usan reciben lo nuevo sin reiniciarse.

## MCP: operar desde Claude
`code/mcp` es un servidor MCP en Rust que traduce la API a herramientas. Habla por stdio, así que no abre ningún puerto. Un
binario de unos 3 MB; se compila sin instalar Rust:
```bash
docker run --rm --user "$(id -u):$(id -g)" -e CARGO_HOME=/tmp/cargo -v "$PWD/code/mcp:/src" -w /src rust:1-slim \
  cargo build --release --locked
```
Registrarlo en Claude Code, en la misma máquina que la app (desde la raíz del repositorio):
```bash
claude mcp add --scope user cryptoapp \
  -e CRYPTOAPP_API_CONTROL_TOKEN_FILE="$PWD/deploy/secrets/api-control.token" \
  -- "$PWD/code/mcp/target/release/cryptoapp-mcp"
```
Hace lo mismo que la CLI: consultar, operar en papel, crear usuarios, bajar velas, backtest, entrenar y optimizar. Al crear un
usuario, su contraseña se genera sola y queda en `usuario-<nombre>.password`, junto al token de control: no pasa por el chat.

Para que solo pueda consultar, usa `CRYPTOAPP_API_TOKEN_FILE` con `api.token`: las herramientas de operar ni aparecen. Desde
otro equipo, por SSH y sin abrir puertos:
```bash
claude mcp add --scope user cryptoapp -- ssh pi \
  CRYPTOAPP_API_CONTROL_TOKEN_FILE=cryptoApp/deploy/secrets/api-control.token cryptoApp/code/mcp/target/release/cryptoapp-mcp
```

## Seguridad
- El token de control solo debe tenerlo quien pueda operar. Un asistente que lea webs o correos lleva como mucho el de consulta:
  una página con instrucciones ocultas podría hacerle lanzar o parar estrategias.
- MySQL y la CLI no se ven desde la red. La API se publica solo en `127.0.0.1:8080` de la Pi y exige el
  token (`Authorization: Bearer <contenido de secrets/api.token>`). Para verla desde el móvil usa una VPN (Tailscale o
  WireGuard) y no abras puertos en el router.
- La app usa su propio usuario de MySQL, con permisos solo sobre `bottradingdb`; root solo existe dentro del contenedor.
- La clave de firma de modelos entra como secreto de Docker (`/run/secrets/model_key`), no como variable de entorno visible.
- `deploy/.env`, `secrets/` y `data/` están en `.gitignore`. No los subas nunca.
- Las claves del exchange entran como secreto de Docker. El [modo real](#modo-real) está apagado: esto es paper trading.

## Limitaciones conocidas
- **TensorFlow / modelos Keras:** no hay rueda de `tensorflow==2.21.0` para arm64 (la última es la 2.20.0), así que la imagen
  no lo trae y no carga modelos Keras; sí los de scikit-learn, XGBoost y LightGBM. Para Keras en la Pi habría que fijar en
  el PC y en la imagen una versión que exista para arm64 y reentrenar: el manifiesto rechaza otra versión mayor.menor.
- **Versiones de librerías:** el PC usa `requirements.txt` y la imagen `deploy/requirements.lock` (mismas versiones, con
  hashes). Si cambias una versión, regenera el bloqueo con `pip install uv && deploy/lock-requirements.sh` (un test
  falla si se desincronizan) y reentrena los modelos afectados.
- **Healthcheck:** `/api/v1/health` da 503 si una estrategia ACTIVA se queda sin proceso o sin datos, o si una no consigue
  reanudarse, y Docker marca el contenedor como
  `unhealthy` (`docker ps`), pero **no lo reinicia por sí solo**; para eso haría falta un vigilante aparte. Si el proceso
  Java muere, sí se reinicia.
- **Probado en x86:** la imagen se ha construido y arrancado en x86. En arm64 las dependencias tienen rueda (comprobado
  con `pip download`), pero la primera construcción en la Pi es la prueba real.
