# Despliegue en una Raspberry Pi 5 (Docker)

Una imagen con Java y los motores Python, más MySQL 8, orquestadas con `docker-compose.yml`. Los modelos se
entrenan en tu PC y se copian a la Pi; en la Pi solo corre el paper trading.

## Qué necesitas
- Raspberry Pi 5 (8 GB recomendado) con Raspberry Pi OS de 64 bits y Docker con el plugin Compose.
- **Un SSD** para `deploy/` en vez de la tarjeta SD: MySQL escribe sin parar y la SD se desgasta.
- La clave de firma de modelos de tu PC (`~/.config/cryptoapp/model.key`). Sin ella la Pi rechaza tus modelos.

## Primera puesta en marcha
```bash
git clone https://github.com/alexlp04/cryptoApp.git && cd cryptoApp/deploy
cp env-example .env && nano .env                    # contraseñas largas y distintas
mkdir -p secrets data/models data/results data/logs
cp /ruta/a/model.key secrets/model.key && chmod 600 secrets/model.key
openssl rand -hex 32 > secrets/api.token && chmod 600 secrets/api.token     # token de consulta de la API
openssl rand -hex 32 > secrets/api-control.token && chmod 600 secrets/api-control.token  # token para operar
docker compose up -d --build
```
La primera construcción tarda (Maven y paquetes Python); las siguientes aprovechan la caché. El usuario del
contenedor es el uid 1000, el del primer usuario de Raspberry Pi OS: `data/` y `secrets/model.key` deben ser suyos.

Para construir en el PC y no en la Pi: `docker buildx build --platform linux/arm64 -f deploy/Dockerfile -t cryptoapp .`
(necesita QEMU: `docker run --privileged --rm tonistiigi/binfmt --install arm64`) y pasar la imagen con
`docker save cryptoapp | ssh pi docker load`.

## Uso diario
| Qué | Cómo |
|---|---|
| Usar la CLI (crear usuario, wallet, estrategias) | `docker attach cryptoapp-app-1`; salir sin parar la app: `Ctrl-P` `Ctrl-Q` |
| Ver logs | `docker compose logs -f app` y `data/logs/` |
| Llevar un modelo entrenado | copia el `.pkl` y su `.manifest.json` a `data/models/` (`rsync`/`scp`) |
| Desplegar una estrategia o cambios de código | commit, `git pull` en la Pi y `docker compose up -d --build` (las estrategias van dentro de la imagen) |
| Parar | `docker compose stop`: pausa las estrategias activas con los fondos en reserva; al volver a arrancar se reanudan solas |
| Parar una estrategia de forma definitiva | `stop` en la CLI: no se reanuda sola; vuelve con `start` |
| Copia de la base | `./copia-bd.sh /mnt/data` (ver [Copias de seguridad](#copias-de-seguridad)) |

El contenedor se reinicia solo (`restart: unless-stopped`), también tras un corte de luz, y **las estrategias que estaban
en marcha se reanudan solas** al arrancar (`CRYPTOAPP_AUTORESUME`): tanto tras una parada ordenada como tras una caída
brusca (probado con `docker stop` y con `SIGKILL`). Las que pausaste a mano con `stop` se quedan pausadas. Una estrategia
que ya estaba parada antes de actualizar a esta versión no tiene la marca y no se reanuda sola.

## Copias de seguridad
`copia-bd.sh <punto de montaje>` guarda la base en `Copias/cryptoapp/` de otro disco y conserva las 30 últimas. Si el disco no
está montado o la copia sale incompleta, falla y no borra ninguna anterior. Para hacerla cada noche, sin `sudo`, con `crontab -e`:
```
30 3 * * * $HOME/cryptoApp/deploy/copia-bd.sh /mnt/data >> $HOME/cryptoApp/deploy/data/logs/copia-bd.log 2>&1
```
Restaurar (sustituye los datos actuales):
```bash
docker compose stop app
zcat /mnt/data/Copias/cryptoapp/bottradingdb-AAAA-MM-DD.sql.gz | docker compose exec -T db sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot bottradingdb'
docker compose start app
```
No incluye `.env`, `secrets/` ni los modelos: guárdalos aparte. La copia lleva los usuarios con su contraseña cifrada, así que
no la dejes en una carpeta compartida con más gente.

## API
JSON, con `Authorization: Bearer <token>` (salvo `/health`). El token de consulta (`secrets/api.token`) solo sirve para los
`GET`; el de control (`secrets/api-control.token`), también para operar. Si ese fichero está vacío (`: > secrets/api-control.token`),
nadie puede operar por la API. Con cualquiera se ve todo, también las
estrategias de todos los usuarios de la instalación.

| Ruta | Qué devuelve |
|---|---|
| `/api/v1/health` | `{"status":"UP"}` o 503 `DOWN` (sin token) |
| `/api/v1/status` | estado, estrategias ACTIVAS y por qué es DOWN: sin proceso, monedas sin datos (5 min) o sin arrancar |
| `/api/v1/strategies` | estrategias: estado, capital, riesgo abierto, nº de posiciones abiertas |
| `/api/v1/strategies/{id}/positions?state=open\|closed&limit=100` | posiciones con lado, stop, objetivo, PnL y comisiones |
| `/api/v1/strategies/{id}/pnl` | resultado neto, ganadas/perdidas, comisiones y serie acumulada para la curva |
| `/api/v1/strategies/{id}/ledger?limit=100` | movimientos contables |
| `/api/v1/wallets` | wallets y saldos |
| `/api/v1/external` | datos externos: último valor de cada serie, cuántos titulares hay (sin su texto) y el error de cada fuente |

| `POST /api/v1/wallets` | crea una wallet de papel: `{"usuario","nombre","saldo"}` |
| `POST /api/v1/strategies` | lanza una estrategia en papel: `{"estrategia","modelo"?,"timeframe","simbolos","walletId","capital","riesgo"}` |
| `POST /api/v1/strategies/{id}/stop` \| `/start` | la pausa o la reanuda |
| `POST /api/v1/strategies/{id}/terminate` | la termina y devuelve los fondos; cierra sus posiciones a mercado (503 sin cambiar nada si Binance no da el precio); no se puede deshacer |
| `POST /api/v1/users` | crea un usuario: `{"nombre","password"}` (12 caracteres o más) |
| `POST /api/v1/jobs/fetch` | baja las velas que falten: `{"simbolos","timeframe","dias"?}` |
| `POST /api/v1/jobs/backtest` | `{"estrategia","modelo"?,"timeframe","simbolos","capital"?,"riesgo"}` |
| `POST /api/v1/jobs/train` | `{"modelo","estrategia","timeframe","simbolo","dias"?,"hiperparametros"?}` |
| `POST /api/v1/jobs/optimize` | `{"modelo","estrategia","timeframe","simbolo","dias"?,"pruebas"?}` |
| `GET /api/v1/jobs` \| `/jobs/{id}` \| `POST /jobs/{id}/cancel` | estado y resultado de los trabajos, y cancelar uno |
| `GET /api/v1/catalog` | estrategias disponibles y modelos entrenados |

Los trabajos (`jobs`) responden al momento con su id y van de uno en uno, para no quitarle la máquina a las estrategias en
marcha. La lista vive en memoria: se vacía al reiniciar la app, y un trabajo a medias se pierde. Entrenar en la Pi vale para
modelos pequeños; lo pesado, mejor en el PC. Las redes neuronales no funcionan en la Pi (la imagen no lleva TensorFlow).

Prueba: `curl -H "Authorization: Bearer $(cat secrets/api.token)" http://127.0.0.1:8080/api/v1/strategies`.
Fuera de Docker la API está apagada por defecto; se habilita con `SPRING_MAIN_WEBAPPLICATIONTYPE=servlet` y
`CRYPTOAPP_API_TOKEN` (32+ caracteres; sin él la aplicación no arranca).

### Datos externos
El compose activa `CRYPTOAPP_EXTERNAL_DATA`: la app guarda cada noche (01:10 UTC) miedo y codicia, funding, VIX y el resto de
series, y los titulares cada 4 horas. La primera descarga empieza a los 3 minutos de arrancar y trae desde 2017.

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
- Modo real: sigue rechazado (no hay adaptador de exchange). Esto es paper trading.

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
