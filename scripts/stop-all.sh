#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Apaga todo lo que levanta start-all.sh: primero los microservicios (son los
# que tienen conexiones abiertas contra los brokers), despues los contenedores.
#
#   npm stop              para los servicios y los contenedores
#   npm run reset         ademas borra los volumenes  (= stop-all.sh --volumes)
#
# El --volumes importa mas de lo que parece: un ZooKeeper reutilizado conserva
# metadatos viejos y hace que los topicos reaparezcan con RF=1.
# ---------------------------------------------------------------------------
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

azul=$'\033[1;36m'; verde=$'\033[1;32m'; gris=$'\033[0;90m'; fin=$'\033[0m'
paso() { printf '\n%s==> %s%s\n' "$azul" "$1" "$fin"; }

VOLUMENES=""
for arg in "$@"; do
  if [ "$arg" = "--volumes" ] || [ "$arg" = "-v" ]; then
    VOLUMENES="-v"
  fi
done

paso "Deteniendo los microservicios"
bash scripts/stop-local.sh || true

paso "Deteniendo RabbitMQ"
docker compose -f infra/mq/compose.yml down $VOLUMENES || true

paso "Deteniendo Kafka"
docker compose -f infra/kafka/compose.yml down $VOLUMENES || true

if [ -n "$VOLUMENES" ]; then
  printf '\n%sTodo apagado y volumenes borrados: el proximo arranque parte limpio.%s\n\n' "$verde" "$fin"
else
  printf '\n%sTodo apagado.%s %sLos datos de los brokers siguen ahi; usa npm run reset para borrarlos.%s\n\n' \
    "$verde" "$fin" "$gris" "$fin"
fi
