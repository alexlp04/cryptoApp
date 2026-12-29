#!/usr/bin/env bash
# Copia la base de datos en otro disco y conserva las 30 últimas. Uso: copia-bd.sh <punto de montaje, p. ej. /mnt/data>
set -euo pipefail
umask 077

disco="${1:?Uso: copia-bd.sh <punto de montaje>}"
# Sin el disco montado, la carpeta estaría en la propia tarjeta SD: no serviría de copia.
mountpoint -q "$disco" || { echo "$(date '+%F %T') ERROR: $disco no está montado; no se copia" >&2; exit 1; }

cd "$(dirname "$0")"
destino="$disco/Copias/cryptoapp"
copia="$destino/bottradingdb-$(date +%F).sql.gz"
mkdir -p "$destino"
trap 'rm -f "$copia.parcial"' EXIT

# shellcheck disable=SC2016  # las variables son las del contenedor: la contraseña no sale de él
docker compose exec -T db sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -uroot --single-transaction --no-tablespaces "$MYSQL_DATABASE"' \
  </dev/null | gzip >"$copia.parcial"
zcat "$copia.parcial" | tail -n 1 | grep -q '^-- Dump completed' || { echo "$(date '+%F %T') ERROR: copia incompleta" >&2; exit 1; }
mv "$copia.parcial" "$copia"

# Por número y no por antigüedad: si la copia falla semanas, las que hay no se borran.
find "$destino" -name 'bottradingdb-*.sql.gz' | sort | head -n -30 | xargs -r -d '\n' rm --
echo "$(date '+%F %T') copia hecha: $copia ($(du -h "$copia" | cut -f1))"
