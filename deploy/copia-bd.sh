#!/usr/bin/env bash
# Copia la base de datos en otro disco y conserva las 30 últimas. Uso: copia-bd.sh
# La carpeta va en CRYPTOAPP_BACKUP_DIR (en el entorno o en deploy/.env).
set -euo pipefail
umask 077

fallo() { echo "$(date '+%F %T') ERROR: $*" >&2; exit 1; }

cd "$(dirname "$0")"
destino="${CRYPTOAPP_BACKUP_DIR:-}"
if [ -z "$destino" ] && [ -f .env ]; then
    # Se lee como texto, sin ejecutarlo: el .env no es un guion de shell. Se quitan las comillas y el fin de línea.
    destino="$(sed -n 's/^CRYPTOAPP_BACKUP_DIR=//p' .env | tail -n 1 | sed 's/[[:space:]]*$//; s/^"\(.*\)"$/\1/')"
fi
[ -n "$destino" ] || fallo "falta CRYPTOAPP_BACKUP_DIR (en deploy/.env); no se copia"

# El disco se mira antes de crear nada, en la primera carpeta que ya existe: con el disco sin montar sería una de la
# tarjeta, y una copia en el mismo disco que la base no sirve.
existente="$destino"
while [ ! -e "$existente" ]; do existente="$(dirname "$existente")"; done
[ "$(stat -L -c %d "$existente")" != "$(stat -L -c %d .)" ] ||
    fallo "$destino está en el mismo disco que deploy/ (¿disco sin montar?); no se copia"
mkdir -p "$destino" || fallo "no se puede crear $destino"

copia="$destino/bottradingdb-$(date +%F_%H%M%S).sql.gz"
trap 'rm -f "$copia.parcial"' EXIT

# shellcheck disable=SC2016  # las variables son las del contenedor: la contraseña no sale de él
docker compose exec -T db sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -uroot --single-transaction --no-tablespaces "$MYSQL_DATABASE"' \
  </dev/null | gzip >"$copia.parcial"
zcat "$copia.parcial" | tail -n 1 | grep -q '^-- Dump completed' || fallo "copia incompleta"
mv "$copia.parcial" "$copia"

# Por número y no por antigüedad: si la copia falla semanas, las que hay no se borran.
# En orden C, la del nombre antiguo (sin hora) queda como la más vieja de su día.
find "$destino" -name 'bottradingdb-*.sql.gz' | LC_ALL=C sort | head -n -30 | xargs -r -d '\n' rm --

# La app mira la fecha de este fichero para avisar si la copia se atrasa.
mkdir -p data/logs
date '+%F %T' >data/logs/ultima-copia
echo "$(date '+%F %T') copia hecha: $copia ($(du -h "$copia" | cut -f1))"
