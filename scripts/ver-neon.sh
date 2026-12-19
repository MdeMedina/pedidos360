#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Enseña que los datos viven en PostgreSQL gestionado (Neon), no en local.
# Indicador 5 de la rubrica.
#
#   bash scripts/ver-neon.sh
#
# La URL de infra/apps/.env.cloud es JDBC y psql no la entiende: hay que
# quitarle el prefijo jdbc:, sacar currentSchema (que es cosa de Hibernate) y
# pasar usuario y clave como parametros.
# ---------------------------------------------------------------------------
set -euo pipefail
cd "$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

ENV_CLOUD="infra/apps/.env.cloud"
[ -f "$ENV_CLOUD" ] || { echo "Falta $ENV_CLOUD"; exit 1; }
set -a; # shellcheck disable=SC1090
source "$ENV_CLOUD"; set +a

URL=$(python3 -c "
import os, re
u = os.environ['PEDIDOS360_DB_URL'].replace('jdbc:', '')
u = re.sub(r'[?&]currentSchema=[^&]*', '', u)
sep = '&' if '?' in u else '?'
print(f\"{u}{sep}user={os.environ['PEDIDOS360_DB_USER']}&password={os.environ['PEDIDOS360_DB_PASS']}\")")

echo
echo "Servidor:"
psql "$URL" -tAc "select version();" | cut -c1-60 | sed 's/^/  /'
echo
echo "Un esquema por microservicio:"
psql "$URL" -c "select table_schema, count(*) as tablas
                from information_schema.tables
                where table_schema in ('orders','catalog','report','audit')
                group by table_schema order by table_schema;"
echo "Ultimos pedidos:"
psql "$URL" -c "select id, total, created_at from orders.orders
                order by created_at desc limit 5;"
