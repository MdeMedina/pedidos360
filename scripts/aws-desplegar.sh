#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Despliega Pedidos360 en las tres instancias EC2 (paso C de la guia).
#
#   bash scripts/aws-desplegar.sh
#
# Lee las IP de .aws-pedidos360.env, que genera scripts/aws-montar.sh.
#
# Orden obligatorio: mq -> kafka -> apps. Los microservicios mueren al
# arrancar si los brokers no estan listos.
# ---------------------------------------------------------------------------
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

azul=$'\033[1;36m'; verde=$'\033[1;32m'; rojo=$'\033[1;31m'
amarillo=$'\033[1;33m'; gris=$'\033[0;90m'; fin=$'\033[0m'
paso()  { printf '\n%s==> %s%s\n' "$azul" "$1" "$fin"; }
ok()    { printf '    %s%s%s\n' "$verde" "$1" "$fin"; }
aviso() { printf '    %s%s%s\n' "$amarillo" "$1" "$fin"; }
mal()   { printf '    %s%s%s\n' "$rojo" "$1" "$fin"; }
tenue() { printf '    %s%s%s\n' "$gris" "$1" "$fin"; }

ESTADO="$ROOT/.aws-pedidos360.env"
[ -f "$ESTADO" ] || { mal "Falta $ESTADO. Ejecuta antes scripts/aws-montar.sh"; exit 1; }
# shellcheck disable=SC1090
source "$ESTADO"

SSH="ssh -i $CLAVE_PEM -o StrictHostKeyChecking=no -o ConnectTimeout=15"
SCP="scp -i $CLAVE_PEM -o StrictHostKeyChecking=no -o ConnectTimeout=15"

remoto() { $SSH "ec2-user@$1" "$2"; }

esperar_ssh() {  # ip, nombre
  printf '    esperando a %s ' "$2"
  for _ in $(seq 1 30); do
    if $SSH -o BatchMode=yes "ec2-user@$1" 'ls ~/.pedidos360-ready' >/dev/null 2>&1; then
      printf ' listo\n'; return 0
    fi
    printf '.'; sleep 15
  done
  printf '\n'; mal "$2 no respondio o el user data fallo"
  tenue "Mira:  $SSH ec2-user@$1 'sudo tail -40 /var/log/cloud-init-output.log'"
  return 1
}

# ------------------------------------------------------- 0 · paquete
paso "Empaquetando (compila los 8 jars, tarda unos minutos)"
if [ -f dist-ec2/pedidos360-apps.tgz ] && [ "${REUSAR:-}" = "1" ]; then
  tenue "Reusando dist-ec2/pedidos360-apps.tgz (REUSAR=1)"
else
  bash scripts/package-for-ec2.sh >/dev/null
fi
ok "dist-ec2/pedidos360-apps.tgz ($(du -h dist-ec2/pedidos360-apps.tgz | cut -f1))"

paso "Comprobando que las tres instancias respondan"
esperar_ssh "$IP_APPS"  ec2-apps
# mq y kafka no tienen IP publica propia asignada por el script de montaje, asi
# que se alcanzan por su IP privada SOLO desde dentro de la VPC. Si tienen
# publica, se usa; si no, se salta a traves de ec2-apps.
IP_MQ_SSH="${IP_MQ_PUBLICA:-$IP_MQ}"
IP_KAFKA_SSH="${IP_KAFKA_PUBLICA:-$IP_KAFKA}"

# ------------------------------------------------------- C.1 · ec2-mq
paso "C.1 · RabbitMQ en ec2-mq ($IP_MQ)"
# Solo los archivos que hacen falta. Sin rabbitmq.conf y definitions.json,
# rabbit1 arranca como nodo suelto y no se forma el cluster.
remoto "$IP_MQ_SSH" 'mkdir -p ~/pedidos360'
$SCP infra/mq/compose.yml       "ec2-user@$IP_MQ_SSH:~/pedidos360/compose.mq.yml" >/dev/null
$SCP infra/mq/rabbitmq.conf     "ec2-user@$IP_MQ_SSH:~/pedidos360/" >/dev/null
$SCP infra/mq/definitions.json  "ec2-user@$IP_MQ_SSH:~/pedidos360/" >/dev/null
remoto "$IP_MQ_SSH" '
  set -e
  cd pedidos360
  docker network create pedidos360-net 2>/dev/null || true
  docker compose -f compose.mq.yml up -d
'
ok "Clúster de dos nodos levantado"

# ------------------------------------------------------- C.2 · ec2-kafka
paso "C.2 · Kafka en ec2-kafka ($IP_KAFKA)"
remoto "$IP_KAFKA_SSH" 'mkdir -p ~/pedidos360'
$SCP infra/kafka/compose.yml "ec2-user@$IP_KAFKA_SSH:~/pedidos360/compose.kafka.yml" >/dev/null

# El sed NO es opcional. Si el advertised listener queda en localhost, los
# clientes conectan y fallan DESPUES del handshake, intentando hablar con un
# host que no existe. Es el error de Kafka mas desconcertante que hay.
remoto "$IP_KAFKA_SSH" "
  set -e
  cd pedidos360
  sed -i 's|EXTERNAL://localhost:9092|EXTERNAL://$IP_KAFKA:9092|' compose.kafka.yml
  sed -i 's|EXTERNAL://localhost:9093|EXTERNAL://$IP_KAFKA:9093|' compose.kafka.yml
  sed -i 's|EXTERNAL://localhost:9094|EXTERNAL://$IP_KAFKA:9094|' compose.kafka.yml
  echo '--- advertised listeners ---'
  grep ADVERTISED compose.kafka.yml
  docker network create pedidos360-net 2>/dev/null || true
  docker compose -f compose.kafka.yml up -d
"
ok "3 ZooKeeper + 3 brokers + Kafka UI levantados"

paso "Esperando a que el ensemble de ZooKeeper forme quorum"
sleep 45
remoto "$IP_KAFKA_SSH" '
  for n in 1 2 3; do
    printf "    zookeeper%s  " "$n"
    docker exec pedidos360-zookeeper$n sh -c "echo srvr | nc -w 2 localhost 2181" 2>/dev/null \
      | grep "^Mode:" || echo "aun sin quorum"
  done
' || aviso "No pude leer el ensemble todavia; dale un minuto mas"

# ------------------------------------------------------- C.3 · ec2-apps
paso "C.3 · Microservicios en ec2-apps ($IP_APPS)"
$SCP dist-ec2/pedidos360-apps.tgz "ec2-user@$IP_APPS:~/" >/dev/null

# PEDIDOS360_CORS_ENABLED=false es obligatorio: detras del gateway, si la app y
# el gateway anaden cabeceras CORS la respuesta llega con dos
# Access-Control-Allow-Origin y el navegador la descarta.
#
# Dos audiencias: el claim aud sera el GUID o el URI segun la version del
# token. Aceptar ambas evita un 401 intermitente dificil de rastrear.
remoto "$IP_APPS" "
  set -e
  tar -xzf pedidos360-apps.tgz && cd pedidos360
  cat > .env <<'ENVEOF'
SPRING_PROFILES_ACTIVE=azure
PEDIDOS360_ISSUER_URI=https://login.microsoftonline.com/41f0982b-bfd4-40ea-8b24-cd683cd0f362/v2.0
PEDIDOS360_AUDIENCES=api://pedidos360-api,1e8d01fa-bd60-4403-ae34-4288007ed4dd
PEDIDOS360_JWK_SET_URI=https://login.microsoftonline.com/41f0982b-bfd4-40ea-8b24-cd683cd0f362/discovery/v2.0/keys
PEDIDOS360_CORS_ENABLED=false
RABBITMQ_USER=pedidos360
RABBITMQ_PASSWORD=pedidos360
PEDIDOS360_RABBIT_ENABLED=true
PEDIDOS360_KAFKA_ENABLED=true
ENVEOF
  echo \"RABBITMQ_ADDRESSES=$IP_MQ:5672,$IP_MQ:5673\" >> .env
  echo \"KAFKA_BOOTSTRAP=$IP_KAFKA:9092,$IP_KAFKA:9093,$IP_KAFKA:9094\" >> .env
  docker network create pedidos360-net 2>/dev/null || true
  docker compose --env-file .env up -d
"
ok "8 microservicios arrancando"

# ------------------------------------------------------- C.4 · verificar
paso "C.4 · Verificando desde tu maquina"
printf '    esperando al BFF '
SALUD=""
for _ in $(seq 1 30); do
  SALUD=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 \
          "http://$IP_APPS:8080/actuator/health" 2>/dev/null || echo 000)
  [ "$SALUD" = "200" ] && break
  printf '.'; sleep 20
done
printf '\n'

if [ "$SALUD" = "200" ]; then
  ok "health  -> 200 UP"
else
  mal "health  -> $SALUD (deberia ser 200)"
  tenue "Mira:  $SSH ec2-user@$IP_APPS 'cd pedidos360 && docker compose logs --tail 40 bff-svc'"
fi

SIN_TOKEN=$(curl -s -o /dev/null -w '%{http_code}' --max-time 15 \
            "http://$IP_APPS:8080/api/orders" 2>/dev/null || echo 000)
if [ "$SIN_TOKEN" = "401" ]; then
  ok "sin token -> 401  (correcto: el backend esta vivo y exige token)"
else
  aviso "sin token -> $SIN_TOKEN (se esperaba 401)"
fi

paso "Hecho"
cat <<EOF

  Backend          http://$IP_APPS:8080
  Kafka UI         http://$IP_KAFKA:8090    (solo desde la VPC)
  RabbitMQ consola http://$IP_MQ:15672      (solo desde la VPC)

EOF
tenue "Siguiente: el API Gateway (paso D de docs/05-AWS-DESDE-CERO.md)"
tenue "y poner apiBaseUrl en frontend-pedidos360/src/environments/environment.ts"
