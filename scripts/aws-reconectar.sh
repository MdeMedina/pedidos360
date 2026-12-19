#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Reconecta con el laboratorio despues de que se detenga y se vuelva a iniciar.
#
#   bash scripts/aws-reconectar.sh
#
# Cuando el lab se DETIENE y arranca otra vez cambian dos cosas, y ninguna es
# la aplicacion:
#
#   1. Las IP PUBLICAS de ec2-mq y ec2-kafka, que son efimeras. La de ec2-apps
#      no, porque tiene IP elastica. Las PRIVADAS nunca cambian, asi que el
#      .env de las aplicaciones y los advertised listeners siguen validos.
#   2. Tu propia IP publica, si te mueves de red. Los security groups solo
#      dejan entrar a la IP con la que se crearon, de modo que SSH y las
#      consolas dejan de responder aunque las maquinas esten perfectas.
#
# Este script arregla las dos y deja .aws-pedidos360.env al dia.
# ---------------------------------------------------------------------------
set -euo pipefail
cd "$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

verde=$'\033[1;32m'; rojo=$'\033[1;31m'; azul=$'\033[1;36m'; gris=$'\033[0;90m'; fin=$'\033[0m'
paso() { printf '\n%s==> %s%s\n' "$azul" "$1" "$fin"; }
ok()   { printf '    %s%s%s\n' "$verde" "$1" "$fin"; }
mal()  { printf '    %s%s%s\n' "$rojo" "$1" "$fin"; }
tenue(){ printf '    %s%s%s\n' "$gris" "$1" "$fin"; }

REGION="${AWS_REGION:-us-east-1}"
ESTADO=".aws-pedidos360.env"

paso "Credenciales"
aws sts get-caller-identity >/dev/null 2>&1 || {
  mal "Caducadas. En AWS Academy: Start Lab, espera el circulo verde,"
  mal "AWS Details -> AWS CLI -> Show, y pega el bloque en ~/.aws/credentials"
  exit 1; }
ok "Validas"

paso "Buscando las instancias"
leer_ip() {  # nombre, campo
  aws ec2 describe-instances --region "$REGION" \
    --filters "Name=tag:Name,Values=$1" "Name=instance-state-name,Values=running" \
    --query "Reservations[].Instances[].$2 | [0]" --output text 2>/dev/null
}
IP_APPS=$(leer_ip ec2-apps PublicIpAddress)
IP_MQ_PUB=$(leer_ip ec2-mq PublicIpAddress)
IP_KF_PUB=$(leer_ip ec2-kafka PublicIpAddress)
IP_MQ_PRIV=$(leer_ip ec2-mq PrivateIpAddress)
IP_KF_PRIV=$(leer_ip ec2-kafka PrivateIpAddress)

for par in "ec2-apps:$IP_APPS" "ec2-mq:$IP_MQ_PUB" "ec2-kafka:$IP_KF_PUB"; do
  n="${par%%:*}"; v="${par##*:}"
  if [ "$v" = "None" ] || [ -z "$v" ]; then
    mal "$n no esta corriendo. Arrancala en la consola de EC2, o si no existe"
    mal "el lab se reseteo: usa aws-montar.sh + aws-desplegar.sh + aws-gateway.sh"
    exit 1
  fi
  ok "$n  $v"
done
tenue "privadas (no cambian): mq $IP_MQ_PRIV · kafka $IP_KF_PRIV"

paso "Abriendo los security groups para tu IP actual"
MIIP=$(curl -s --max-time 20 https://checkip.amazonaws.com | tr -d '\n')
ok "Tu IP: $MIIP"
sg_id() { aws ec2 describe-security-groups --region "$REGION" \
            --filters "Name=group-name,Values=$1" --query 'SecurityGroups[0].GroupId' --output text 2>/dev/null; }
abrir() {  # grupo, puerto
  aws ec2 authorize-security-group-ingress --region "$REGION" \
    --group-id "$1" --protocol tcp --port "$2" --cidr "$MIIP/32" >/dev/null 2>&1 \
    && printf '    %s%-16s %-6s abierto%s\n' "$verde" "$3" "$2" "$fin" \
    || printf '    %s%-16s %-6s ya estaba%s\n' "$gris" "$3" "$2" "$fin"
}
SG_APPS=$(sg_id pedidos360-apps); SG_MQ=$(sg_id pedidos360-mq); SG_KF=$(sg_id pedidos360-kafka)
abrir "$SG_APPS" 22 pedidos360-apps
abrir "$SG_APPS" 8080 pedidos360-apps
for p in 22 15672 15673; do abrir "$SG_MQ" $p pedidos360-mq; done
for p in 22 8090; do abrir "$SG_KF" $p pedidos360-kafka; done

paso "Guardando las direcciones nuevas"
python3 - "$IP_APPS" "$IP_MQ_PUB" "$IP_KF_PUB" <<'PY'
import pathlib, re, sys
apps, mq, kf = sys.argv[1:4]
p = pathlib.Path(".aws-pedidos360.env")
t = p.read_text()
for clave, valor in (("IP_APPS", apps), ("IP_MQ_PUBLICA", mq), ("IP_KAFKA_PUBLICA", kf)):
    t = re.sub(rf'^{clave}=.*$', f'{clave}={valor}', t, flags=re.M)
p.write_text(t)
PY
ok "$ESTADO al dia"

# shellcheck disable=SC1090
source "$ESTADO"

paso "Levantando lo que no haya arrancado solo"
CLAVE="${CLAVE_PEM:-$HOME/pedidos360-key.pem}"
entrar() { ssh -i "$CLAVE" -o StrictHostKeyChecking=no -o ConnectTimeout=20 ec2-user@"$1" "$2" 2>/dev/null; }
entrar "$IP_MQ_PUB"  'cd pedidos360-mq 2>/dev/null && docker compose up -d >/dev/null 2>&1' || true
entrar "$IP_KF_PUB"  'cd pedidos360-kafka 2>/dev/null && docker compose up -d >/dev/null 2>&1' || true
entrar "$IP_APPS"    'cd pedidos360 2>/dev/null && docker compose --env-file .env up -d >/dev/null 2>&1' || true
ok "Ordenes enviadas"

paso "Comprobando"
probar() {
  local etiqueta="$1" esperado="$2"; shift 2
  local got; got=$(curl -s -o /dev/null -w '%{http_code}' --max-time 25 "$@" 2>/dev/null || echo 000)
  if [ "$got" = "$esperado" ]; then printf '    %s%-12s %s%s\n' "$verde" "$etiqueta" "$got" "$fin"
  else printf '    %s%-12s %s (se esperaba %s)%s\n' "$rojo" "$etiqueta" "$got" "$esperado" "$fin"; fi
}
probar "gateway"   200 "$API_INVOKE_URL/actuator/health"
probar "sin token" 401 "$API_INVOKE_URL/api/orders"
probar "rabbit"    200 -u pedidos360:pedidos360 "http://$IP_MQ_PUB:15672/api/nodes"
probar "kafka ui"  200 "http://$IP_KF_PUB:8090/api/clusters"

cat <<EOF

  Consolas:
    RabbitMQ  http://$IP_MQ_PUB:15672   pedidos360 / pedidos360
    Kafka     http://$IP_KF_PUB:8090

  El gateway NO cambia: $API_INVOKE_URL
  (tiene IP elastica detras, asi que environment.ts sigue valido)

EOF
