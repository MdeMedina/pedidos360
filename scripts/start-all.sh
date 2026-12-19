#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Levanta TODO el stack local de Pedidos360 en el orden correcto:
#
#   1. Clusteres de Kafka (3 brokers) y RabbitMQ (2 nodos) en Docker
#   2. Los 8 microservicios, CON la mensajeria activada
#   3. El frontend de Angular, en primer plano
#
# El orden importa: notify muere al arrancar si RabbitMQ no esta listo, y
# kafkaadmin se queda unhealthy si no encuentra brokers. Por eso se espera a
# que los contenedores esten "healthy" antes de compilar nada.
#
#   npm start      este script
#   npm stop       lo apaga todo
#   npm run reset  lo apaga y borra los volumenes (metadatos frescos)
# ---------------------------------------------------------------------------
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

# --cloud  manda la persistencia a PostgreSQL gestionado (Neon) en vez de H2.
# --entra  activa el perfil azure: el backend valida los JWT REALES de Entra ID
#          contra las claves publicas de Microsoft, en vez de los tokens de
#          demo que emite /dev/token.
PERFIL="dev"
ENTRA="no"
for arg in "$@"; do
  case "$arg" in
    --cloud) PERFIL="cloud" ;;
    --entra) ENTRA="si" ;;
  esac
done

azul=$'\033[1;36m'; verde=$'\033[1;32m'; rojo=$'\033[1;31m'; gris=$'\033[0;90m'; fin=$'\033[0m'
paso() { printf '\n%s==> %s%s\n' "$azul" "$1" "$fin"; }
ok()   { printf '    %s%s%s\n' "$verde" "$1" "$fin"; }
mal()  { printf '    %s%s%s\n' "$rojo" "$1" "$fin"; }
tenue(){ printf '    %s%s%s\n' "$gris" "$1" "$fin"; }

# --------------------------------------------------------------- 1 · Docker
paso "Comprobando Docker"
if ! docker info >/dev/null 2>&1; then
  mal "Docker Desktop no esta corriendo."
  tenue "Abrelo, espera a que el icono deje de moverse y vuelve a ejecutar: npm start"
  exit 1
fi
ok "Docker responde"

# ----------------------------------------------------------------- 2 · Red
if docker network inspect pedidos360-net >/dev/null 2>&1; then
  tenue "La red pedidos360-net ya existe"
else
  paso "Creando la red pedidos360-net"
  docker network create pedidos360-net >/dev/null
  ok "Creada"
fi

# ------------------------------------------------------------- 3 · Brokers
paso "Levantando Kafka (ensemble de 3 ZooKeeper + 3 brokers + Kafka UI)"
docker compose -f infra/kafka/compose.yml up -d

paso "Levantando RabbitMQ (clúster de 2 nodos)"
docker compose -f infra/mq/compose.yml up -d

# Devuelve el estado de salud si el contenedor tiene healthcheck, y el estado
# del contenedor si no lo tiene. Asi "running" solo aparece donde es suficiente.
estado_de() {
  docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' \
    "$1" 2>/dev/null || echo ausente
}

esperar() {
  local nombre="$1" intentos="${2:-120}" estado=''
  for ((i = 1; i <= intentos; i++)); do
    estado="$(estado_de "$nombre")"
    case "$estado" in
      healthy|running) ok "$nombre · $estado"; return 0 ;;
      ausente)         sleep 2; continue ;;
      *)               sleep 2 ;;
    esac
  done
  mal "$nombre sigue en '$estado' tras $((intentos * 2))s"
  tenue "Mira sus logs con: docker logs $nombre"
  return 1
}

paso "Esperando a que los brokers esten sanos (esto es lo que mas tarda)"
fallo=0
for c in pedidos360-zookeeper1 pedidos360-zookeeper2 pedidos360-zookeeper3 \
         pedidos360-kafka1 pedidos360-kafka2 pedidos360-kafka3 \
         pedidos360-rabbit1 pedidos360-rabbit2; do
  esperar "$c" || fallo=1
done

if [ "$fallo" -ne 0 ]; then
  mal "Algun broker no llego a estar sano. No sigo: los microservicios moririan al arrancar."
  tenue "Si vienes de una sesion anterior, lo mas probable es metadatos viejos. Prueba:"
  tenue "  npm run reset && npm start"
  exit 1
fi

# ------------------------------------------------------ 4 · Microservicios
# Sin estas tres variables los servicios arrancan con la mensajeria APAGADA
# (ver los application.yml: el valor por defecto es false) y no fluye ningun
# evento. Se exportan aqui, no en ningun .env, para no tocar la configuracion
# del repositorio.
export PEDIDOS360_KAFKA_ENABLED=true
export PEDIDOS360_RABBIT_ENABLED=true
export KAFKA_BOOTSTRAP="localhost:9092,localhost:9093,localhost:9094"

# Perfil cloud: las credenciales se leen de un archivo que NO esta en el
# repositorio. Si falta, se para aqui en vez de arrancar contra H2 creyendo que
# esta usando la base cloud, que es el fallo silencioso que de verdad duele.
if [ "$PERFIL" = "cloud" ]; then
  ENV_CLOUD="$ROOT/infra/apps/.env.cloud"
  if [ ! -f "$ENV_CLOUD" ]; then
    mal "Falta $ENV_CLOUD"
    tenue "Copialo del ejemplo y pon ahi la cadena de Neon:"
    tenue "  cp infra/apps/.env.cloud.example infra/apps/.env.cloud"
    exit 1
  fi
  set -a
  # shellcheck disable=SC1090
  . "$ENV_CLOUD"
  set +a
  # Los perfiles de Spring se SUMAN, no se reemplazan. "cloud" solo cambia el
  # datasource; el perfil base sigue aportando lo demas. Poniendo cloud a secas
  # se expulsa a dev, y con el se va el decodificador JWT @Profile("dev") y el
  # issuer-uri que solo existe bajo el perfil azure: el servicio no arranca.
  export SPRING_PROFILES_ACTIVE="${SPRING_PROFILES_ACTIVE:-dev},cloud"
  ok "Perfiles activos: $SPRING_PROFILES_ACTIVE (persistencia en PostgreSQL gestionado)"
fi

# Perfil azure para el login real. NO se carga infra/apps/.env: ese archivo es
# para el despliegue en EC2 y trae direcciones privadas de AWS y
# PEDIDOS360_CORS_ENABLED=false. En local no hay gateway que ponga las
# cabeceras CORS, asi que tienen que venir de la aplicacion.
#
# El resto de valores (issuer, audiencias, JWKS) ya traen el valor correcto por
# defecto en los application.yml, asi que no hay nada mas que exportar.
if [ "$ENTRA" = "si" ]; then
  # Los DOS perfiles. azure trae el decodificador de Entra ID; dev mantiene vivo
  # /dev/token y el selector de rol. Con los dos, el backend enruta cada token a
  # su validador segun el emisor, asi que se puede hacer el login real Y cambiar
  # de rol sin reiniciar nada a mitad de la defensa.
  export SPRING_PROFILES_ACTIVE="dev,azure"
  export PEDIDOS360_CORS_ENABLED=true
  ok "Perfiles dev,azure: login real de Entra ID + roles de demo, a la vez"
fi

paso "Compilando y arrancando los 8 microservicios (mensajeria activada)"
tenue "PEDIDOS360_KAFKA_ENABLED=true · PEDIDOS360_RABBIT_ENABLED=true · perfil=$PERFIL"
bash scripts/run-local.sh

# ------------------------------------------------------------ 5 · Frontend
if [ ! -d frontend-pedidos360/node_modules ]; then
  paso "Instalando dependencias del frontend (solo la primera vez)"
  (cd frontend-pedidos360 && npm install)
fi

cat <<TXT

${verde}Todo arriba.${fin}

  ${azul}Aplicacion${fin}        http://localhost:4200
  ${azul}Kafka UI${fin}          http://localhost:8090
  ${azul}RabbitMQ${fin}          http://localhost:15672  y  :15673   (pedidos360 / pedidos360)
  ${azul}Swagger kafkaadmin${fin} http://localhost:8087/swagger-ui.html

  Panel de la EP5: entra como Admin y abre ${azul}🌊 Tópicos${fin} en el menu lateral.

  ${gris}Logs de los microservicios en .logs/ · pararlo todo con  npm stop${fin}

Arrancando Angular. ${gris}Ctrl-C aqui para el frontend; los servicios y los
contenedores siguen corriendo hasta que ejecutes npm stop.${fin}

TXT

# Sin esto, la CLI de Angular pregunta si quiere mandar datos de uso a Google y
# se queda esperando una respuesta que nadie va a escribir: el arranque se
# cuelga ahi para siempre. En false ni recoge ni pregunta.
export NG_CLI_ANALYTICS=false

# ng serve se queda en primer plano: es lo que mantiene viva esta terminal.
cd frontend-pedidos360 && npm start
