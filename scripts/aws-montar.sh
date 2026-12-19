#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Monta la infraestructura de AWS del Caso 0 sin tocar la consola web.
#
#   bash scripts/aws-montar.sh
#
# Hace los pasos A y B de docs/05-AWS-DESDE-CERO.md:
#   A  los tres security groups con sus reglas
#   B  el key pair, las tres instancias y la IP elastica
#
# Es IDEMPOTENTE: si algo ya existe lo reutiliza en vez de fallar. Puedes
# ejecutarlo dos veces sin romper nada.
#
# Lo que NO hace y queda para despues: desplegar por SSH (paso C) y el API
# Gateway (paso D). Para eso usa scripts/aws-desplegar.sh.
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

REGION="${AWS_REGION:-us-east-1}"
CLAVE="pedidos360-key"
RUTA_CLAVE="$HOME/${CLAVE}.pem"
ESTADO="$ROOT/.aws-pedidos360.env"

# ------------------------------------------------------- 0 · credenciales
paso "Comprobando credenciales de AWS"
if ! IDENT=$(aws sts get-caller-identity --output json 2>&1); then
  mal "Las credenciales no sirven."
  echo "$IDENT" | tenue "$(cat)" 2>/dev/null || echo "$IDENT"
  echo
  tenue "En AWS Academy: Start Lab, espera al punto verde, pulsa 'AWS Details'"
  tenue "-> 'AWS CLI' -> 'Show', copia el bloque entero y pegalo reemplazando"
  tenue "el contenido de  ~/.aws/credentials"
  exit 1
fi
CUENTA=$(echo "$IDENT" | python3 -c "import sys,json;print(json.load(sys.stdin)['Account'])")
ok "Cuenta $CUENTA · region $REGION"

VPC=$(aws ec2 describe-vpcs --region "$REGION" \
      --filters Name=isDefault,Values=true \
      --query 'Vpcs[0].VpcId' --output text)
[ "$VPC" = "None" ] && { mal "No hay VPC por defecto"; exit 1; }
ok "VPC $VPC"

# ------------------------------------------------------- utilidades
sg_id() {
  aws ec2 describe-security-groups --region "$REGION" \
    --filters Name=group-name,Values="$1" Name=vpc-id,Values="$VPC" \
    --query 'SecurityGroups[0].GroupId' --output text 2>/dev/null
}

crear_sg() {  # nombre, descripcion
  local id; id=$(sg_id "$1")
  if [ "$id" != "None" ] && [ -n "$id" ]; then
    tenue "$1 ya existe ($id)"; echo "$id"; return
  fi
  if ! id=$(aws ec2 create-security-group --region "$REGION" \
        --group-name "$1" --description "$2" --vpc-id "$VPC" \
        --query 'GroupId' --output text 2>&1); then
    mal "No pude crear el security group $1:"
    printf '    %s\n' "$id" >&2
    exit 1
  fi
  echo "$id"
}

# Una regla que ya existe devuelve InvalidPermission.Duplicate: no es un error.
regla_cidr() {  # sg, puerto, cidr
  aws ec2 authorize-security-group-ingress --region "$REGION" \
    --group-id "$1" --protocol tcp --port "$2" --cidr "$3" >/dev/null 2>&1 || true
}
regla_sg() {    # sg_destino, puerto, sg_origen
  aws ec2 authorize-security-group-ingress --region "$REGION" \
    --group-id "$1" --protocol tcp --port "$2" --source-group "$3" >/dev/null 2>&1 || true
}

# ------------------------------------------------------- A · security groups
paso "A · Security groups"

MI_IP=$(curl -s --max-time 10 https://checkip.amazonaws.com | tr -d '\n')
[ -z "$MI_IP" ] && { mal "No pude averiguar tu IP publica"; exit 1; }
ok "Tu IP publica: $MI_IP  (el SSH y las consolas se abren solo a ella)"

SG_APPS=$(crear_sg pedidos360-apps  "Pedidos360 apps")
SG_MQ=$(crear_sg   pedidos360-mq    "Pedidos360 RabbitMQ")
SG_KAFKA=$(crear_sg pedidos360-kafka "Pedidos360 Kafka")
ok "apps  $SG_APPS"
ok "mq    $SG_MQ"
ok "kafka $SG_KAFKA"

# apps: SSH solo para ti; 8080 abierto porque API Gateway no tiene IP fija.
regla_cidr "$SG_APPS" 22   "$MI_IP/32"
regla_cidr "$SG_APPS" 8080 "0.0.0.0/0"

# mq: el origen es el SG de apps, no un CIDR. Si la IP de apps cambia, la
# regla sigue valiendo.
regla_cidr "$SG_MQ" 22    "$MI_IP/32"
regla_sg   "$SG_MQ" 5672  "$SG_APPS"
regla_sg   "$SG_MQ" 5673  "$SG_APPS"
regla_cidr "$SG_MQ" 15672 "$MI_IP/32"
regla_cidr "$SG_MQ" 15673 "$MI_IP/32"

# kafka: los tres brokers. El cliente pregunta a uno quien lidera cada
# particion y despues habla DIRECTAMENTE con ese broker.
regla_cidr "$SG_KAFKA" 22   "$MI_IP/32"
regla_sg   "$SG_KAFKA" 9092 "$SG_APPS"
regla_sg   "$SG_KAFKA" 9093 "$SG_APPS"
regla_sg   "$SG_KAFKA" 9094 "$SG_APPS"
regla_cidr "$SG_KAFKA" 8090 "$MI_IP/32"
ok "Reglas de entrada aplicadas"

# ------------------------------------------------------- B · key pair
paso "B · Key pair"
if aws ec2 describe-key-pairs --region "$REGION" --key-names "$CLAVE" >/dev/null 2>&1; then
  if [ -f "$RUTA_CLAVE" ]; then
    ok "$CLAVE ya existe y tienes el .pem en $RUTA_CLAVE"
  else
    mal "$CLAVE existe en AWS pero NO tienes el .pem en $RUTA_CLAVE"
    tenue "La clave privada solo se descarga al crearla. Borrando para rehacerla."
    aws ec2 delete-key-pair --region "$REGION" --key-name "$CLAVE"
    aws ec2 create-key-pair --region "$REGION" --key-name "$CLAVE" \
      --query 'KeyMaterial' --output text > "$RUTA_CLAVE"
    chmod 400 "$RUTA_CLAVE"
    ok "Recreada en $RUTA_CLAVE"
  fi
else
  aws ec2 create-key-pair --region "$REGION" --key-name "$CLAVE" \
    --query 'KeyMaterial' --output text > "$RUTA_CLAVE"
  chmod 400 "$RUTA_CLAVE"
  ok "Creada y guardada en $RUTA_CLAVE"
fi

# ------------------------------------------------------- B · instancias
paso "B · Instancias"

AMI=$(aws ssm get-parameters --region "$REGION" \
  --names /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64 \
  --query 'Parameters[0].Value' --output text)
ok "AMI Amazon Linux 2023: $AMI"

USERDATA=$(base64 -i infra/ec2-user-data.sh)

id_instancia() {  # nombre
  aws ec2 describe-instances --region "$REGION" \
    --filters Name=tag:Name,Values="$1" \
              Name=instance-state-name,Values=pending,running,stopping,stopped \
    --query 'Reservations[0].Instances[0].InstanceId' --output text 2>/dev/null
}

lanzar() {  # nombre, tipo, sg, disco
  local id; id=$(id_instancia "$1")
  if [ "$id" != "None" ] && [ -n "$id" ]; then
    tenue "$1 ya existe ($id)"
    # Si estaba parada, la arrancamos: es el caso del laboratorio detenido.
    local estado
    estado=$(aws ec2 describe-instances --region "$REGION" --instance-ids "$id" \
             --query 'Reservations[0].Instances[0].State.Name' --output text)
    if [ "$estado" = "stopped" ]; then
      tenue "  estaba detenida, arrancandola"
      aws ec2 start-instances --region "$REGION" --instance-ids "$id" >/dev/null
    fi
    echo "$id"; return
  fi
  if ! id=$(aws ec2 run-instances --region "$REGION" \
    --image-id "$AMI" --instance-type "$2" \
    --key-name "$CLAVE" --security-group-ids "$3" \
    --user-data "$USERDATA" \
    --block-device-mappings "DeviceName=/dev/xvda,Ebs={VolumeSize=$4,VolumeType=gp3}" \
    --tag-specifications "ResourceType=instance,Tags=[{Key=Name,Value=$1}]" \
    --query 'Instances[0].InstanceId' --output text 2>&1); then
    mal "No pude lanzar $1:"
    printf '    %s\n' "$id" >&2
    exit 1
  fi
  echo "$id"
}

# t3.micro NO sirve: 8 JVM en apps y 3 ZooKeeper + 3 brokers en kafka no caben
# en 1 GB. Los contenedores mueren con OOMKilled minutos despues y el
# docker compose up aparenta haber funcionado.
I_APPS=$(lanzar  ec2-apps  t3.medium "$SG_APPS"  20)
I_MQ=$(lanzar    ec2-mq    t3.small  "$SG_MQ"    10)
I_KAFKA=$(lanzar ec2-kafka t3.medium "$SG_KAFKA" 20)
ok "apps  $I_APPS"
ok "mq    $I_MQ"
ok "kafka $I_KAFKA"

paso "Esperando a que las tres esten running"
aws ec2 wait instance-running --region "$REGION" \
  --instance-ids "$I_APPS" "$I_MQ" "$I_KAFKA"
ok "Las tres estan running"

# ------------------------------------------------------- B.1 · IP elastica
paso "B.1 · IP elastica para ec2-apps"
EIP_ACTUAL=$(aws ec2 describe-addresses --region "$REGION" \
  --filters Name=instance-id,Values="$I_APPS" \
  --query 'Addresses[0].PublicIp' --output text 2>/dev/null)

if [ "$EIP_ACTUAL" != "None" ] && [ -n "$EIP_ACTUAL" ]; then
  IP_APPS="$EIP_ACTUAL"
  ok "Ya tenia una asociada: $IP_APPS"
else
  ALLOC=$(aws ec2 allocate-address --region "$REGION" --domain vpc \
          --query 'AllocationId' --output text)
  aws ec2 associate-address --region "$REGION" \
    --instance-id "$I_APPS" --allocation-id "$ALLOC" >/dev/null
  IP_APPS=$(aws ec2 describe-addresses --region "$REGION" \
            --allocation-ids "$ALLOC" --query 'Addresses[0].PublicIp' --output text)
  ok "Asignada $IP_APPS"
  tenue "Sin esto la IP cambia cada vez que el laboratorio se detiene."
fi

# ------------------------------------------------------- IP privadas
ip_privada() {
  aws ec2 describe-instances --region "$REGION" --instance-ids "$1" \
    --query 'Reservations[0].Instances[0].PrivateIpAddress' --output text
}
IP_MQ=$(ip_privada "$I_MQ")
IP_KAFKA=$(ip_privada "$I_KAFKA")

# En una VPC por defecto las subredes asignan IP publica al lanzar, asi que mq
# y kafka tambien son accesibles por SSH desde fuera. Si no la tuvieran, habria
# que saltar a traves de ec2-apps.
ip_publica() {
  aws ec2 describe-instances --region "$REGION" --instance-ids "$1" \
    --query 'Reservations[0].Instances[0].PublicIpAddress' --output text
}
IP_MQ_PUB=$(ip_publica "$I_MQ")
IP_KAFKA_PUB=$(ip_publica "$I_KAFKA")

# ------------------------------------------------------- guardar estado
cat > "$ESTADO" <<EOF
# Generado por scripts/aws-montar.sh el $(date '+%Y-%m-%d %H:%M')
# Lo lee scripts/aws-desplegar.sh. NO se versiona.
AWS_REGION=$REGION
CLAVE_PEM=$RUTA_CLAVE
I_APPS=$I_APPS
I_MQ=$I_MQ
I_KAFKA=$I_KAFKA
IP_APPS=$IP_APPS
IP_MQ=$IP_MQ
IP_KAFKA=$IP_KAFKA
IP_MQ_PUBLICA=$IP_MQ_PUB
IP_KAFKA_PUBLICA=$IP_KAFKA_PUB
EOF

paso "Listo"
cat <<EOF

  ec2-apps   $IP_APPS      (publica, elastica)   <- la F de la guia
  ec2-mq     $IP_MQ        (privada)             <- la G
  ec2-kafka  $IP_KAFKA     (privada)             <- la H

  Clave SSH: $RUTA_CLAVE

EOF
aviso "El user data tarda 2-3 minutos en instalar Docker. Comprueba con:"
tenue "  ssh -i $RUTA_CLAVE ec2-user@$IP_APPS 'ls ~/.pedidos360-ready && docker compose version'"
echo
tenue "Despues:  bash scripts/aws-desplegar.sh"
