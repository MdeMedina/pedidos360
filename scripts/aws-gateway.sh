#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Crea el API Gateway del Caso 0 (paso D de docs/05-AWS-DESDE-CERO.md).
#
#   bash scripts/aws-gateway.sh
#
# Lee la IP de ec2-apps de .aws-pedidos360.env y deja la URL de invocacion
# escrita en ese mismo archivo, lista para environment.ts.
#
# Es IDEMPOTENTE: si la API ya existe la reutiliza y rehace rutas y
# autorizador, asi que puedes ejecutarlo dos veces.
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
REGION="${AWS_REGION:-us-east-1}"

API_NOMBRE="pedidos360-api"
TENANT="41f0982b-bfd4-40ea-8b24-cd683cd0f362"
# El issuer termina en /v2.0 SIN barra final: AWS lo compara caracter a
# caracter contra el claim iss del token.
ISSUER="https://login.microsoftonline.com/$TENANT/v2.0"
# Dos audiencias: el claim aud sera el GUID o el URI segun la version del
# token. Aceptar ambas evita un 401 intermitente dificil de rastrear.
AUD_URI="api://pedidos360-api"
AUD_GUID="1e8d01fa-bd60-4403-ae34-4288007ed4dd"
ORIGEN="http://localhost:4200"

paso "Comprobando credenciales"
aws sts get-caller-identity >/dev/null 2>&1 || {
  mal "Credenciales caducadas. Pega las nuevas del lab en ~/.aws/credentials"; exit 1; }
ok "OK · region $REGION · backend http://$IP_APPS:8080"

# ------------------------------------------------------- D.1 · la API
paso "D.1 · HTTP API"
API_ID=$(aws apigatewayv2 get-apis --region "$REGION" \
  --query "Items[?Name=='$API_NOMBRE'].ApiId | [0]" --output text 2>/dev/null)

if [ "$API_ID" = "None" ] || [ -z "$API_ID" ]; then
  # CORS se define aqui de una vez. Nunca '*' junto con credenciales.
  API_ID=$(aws apigatewayv2 create-api --region "$REGION" \
    --name "$API_NOMBRE" --protocol-type HTTP \
    --cors-configuration "AllowOrigins=$ORIGEN,AllowHeaders=authorization,content-type,AllowMethods=GET,POST,PUT,PATCH,DELETE,OPTIONS,MaxAge=600,AllowCredentials=true" \
    --query 'ApiId' --output text)
  ok "Creada: $API_ID"
else
  aws apigatewayv2 update-api --region "$REGION" --api-id "$API_ID" \
    --cors-configuration "AllowOrigins=$ORIGEN,AllowHeaders=authorization,content-type,AllowMethods=GET,POST,PUT,PATCH,DELETE,OPTIONS,MaxAge=600,AllowCredentials=true" >/dev/null
  ok "Ya existia: $API_ID (CORS actualizado)"
fi

# La etapa DEBE ser $default. Con una etapa con nombre la URL lleva prefijo
# (/dev/api/orders) y ese prefijo TAMBIEN llega a Spring, que responde 404.
if ! aws apigatewayv2 get-stage --region "$REGION" \
     --api-id "$API_ID" --stage-name '$default' >/dev/null 2>&1; then
  aws apigatewayv2 create-stage --region "$REGION" --api-id "$API_ID" \
    --stage-name '$default' --auto-deploy >/dev/null
  ok 'Etapa $default con auto-deploy'
else
  tenue 'Etapa $default ya existe'
fi

INVOKE="https://${API_ID}.execute-api.${REGION}.amazonaws.com"
ok "Invoke URL: $INVOKE"

# ------------------------------------------------------- limpieza previa
# Rutas y autorizadores se recrean para que el script sea repetible. Las rutas
# van primero: un autorizador atado a una ruta no se puede borrar.
paso "Limpiando rutas y autorizadores anteriores"
for rid in $(aws apigatewayv2 get-routes --region "$REGION" --api-id "$API_ID" \
             --query 'Items[].RouteId' --output text 2>/dev/null); do
  aws apigatewayv2 delete-route --region "$REGION" --api-id "$API_ID" --route-id "$rid" >/dev/null
done
for aid in $(aws apigatewayv2 get-authorizers --region "$REGION" --api-id "$API_ID" \
             --query 'Items[].AuthorizerId' --output text 2>/dev/null); do
  aws apigatewayv2 delete-authorizer --region "$REGION" --api-id "$API_ID" --authorizer-id "$aid" >/dev/null
done
ok "Limpio"

# ------------------------------------------------------- D.2 · integraciones
paso "D.2 · Integraciones"

# /api/{proxy}, NO /{proxy}. En la ruta /api/{proxy+} la variable captura solo
# lo que va DESPUES de /api/. Con /{proxy}, una peticion a /api/catalog/products
# llega al backend como /catalog/products y Spring responde 404.
INT_API=$(aws apigatewayv2 create-integration --region "$REGION" --api-id "$API_ID" \
  --integration-type HTTP_PROXY --integration-method ANY \
  --integration-uri "http://$IP_APPS:8080/api/{proxy}" \
  --payload-format-version 1.0 --query 'IntegrationId' --output text)
ok "/api/{proxy} -> $INT_API"

# Obligatoriamente una integracion aparte, con la URL completa y sin variables.
# Reutilizar la de {proxy} en una ruta sin {proxy+} da:
#   "The following path variables in the integration URI are not present in the
#    route key: proxy"
INT_SALUD=$(aws apigatewayv2 create-integration --region "$REGION" --api-id "$API_ID" \
  --integration-type HTTP_PROXY --integration-method GET \
  --integration-uri "http://$IP_APPS:8080/actuator/health" \
  --payload-format-version 1.0 --query 'IntegrationId' --output text)
ok "/actuator/health -> $INT_SALUD"

# ------------------------------------------------------- D.3 · authorizer
paso "D.3 · JWT Authorizer"
AUTH_ID=$(aws apigatewayv2 create-authorizer --region "$REGION" --api-id "$API_ID" \
  --name entra-id-authorizer --authorizer-type JWT \
  --identity-source '$request.header.Authorization' \
  --jwt-configuration "Issuer=$ISSUER,Audience=$AUD_URI,$AUD_GUID" \
  --query 'AuthorizerId' --output text)
ok "$AUTH_ID"
tenue "issuer   $ISSUER"
tenue "audience $AUD_URI · $AUD_GUID"

# ------------------------------------------------------- D.4 · rutas
paso "D.4 · Rutas"

# Metodos EXPLICITOS, nunca ANY. El CORS automatico del gateway solo responde
# el preflight cuando NINGUNA ruta hace match con el OPTIONS. Con ANY el
# preflight cae en la ruta protegida, llega sin token -el navegador nunca lo
# manda en un preflight- y recibe 401. Crear una ruta OPTIONS explicita tampoco
# sirve: devuelve 403 Invalid CORS request.
for M in GET POST PUT PATCH DELETE; do
  aws apigatewayv2 create-route --region "$REGION" --api-id "$API_ID" \
    --route-key "$M /api/{proxy+}" \
    --target "integrations/$INT_API" \
    --authorization-type JWT --authorizer-id "$AUTH_ID" >/dev/null
  printf '    %s%-7s /api/{proxy+}  (protegida)%s\n' "$verde" "$M" "$fin"
done

# La de salud va SIN autorizador: es la que prueba que el backend esta vivo.
aws apigatewayv2 create-route --region "$REGION" --api-id "$API_ID" \
  --route-key 'GET /actuator/health' \
  --target "integrations/$INT_SALUD" >/dev/null
ok "GET     /actuator/health  (publica)"

tenue "La ruta /api/{proxy+} ya cubre /api/rabbitadmin/..., no hacen falta mas."
tenue "Nunca publiques /dev/{proxy+}: es el emisor de tokens de demo."

sleep 8   # el auto-deploy tarda un par de segundos en propagar

# ------------------------------------------------------- D.6 · verificar
paso "D.6 · Verificando"
probar() {  # etiqueta, esperado, args...
  local etiqueta="$1" esperado="$2"; shift 2
  local got; got=$(curl -s -o /dev/null -w '%{http_code}' --max-time 25 "$@" 2>/dev/null || echo 000)
  if [ "$got" = "$esperado" ]; then
    printf '    %s%-12s -> %s%s\n' "$verde" "$etiqueta" "$got" "$fin"
  else
    printf '    %s%-12s -> %s (se esperaba %s)%s\n' "$rojo" "$etiqueta" "$got" "$esperado" "$fin"
  fi
}
probar "health"    200 "$INVOKE/actuator/health"
probar "sin token" 401 "$INVOKE/api/orders"
probar "token malo" 401 "$INVOKE/api/orders" -H "Authorization: Bearer x"
probar "preflight" 204 -X OPTIONS "$INVOKE/api/orders" \
  -H "Origin: $ORIGEN" -H "Access-Control-Request-Method: GET"

tenue "Si el preflight da 401, hay una ruta con metodo ANY."

# ------------------------------------------------------- guardar
grep -v '^API_INVOKE_URL=' "$ESTADO" > "$ESTADO.tmp" 2>/dev/null || true
mv "$ESTADO.tmp" "$ESTADO"
echo "API_INVOKE_URL=$INVOKE" >> "$ESTADO"

paso "Listo"
cat <<EOF

  URL de invocacion:  $INVOKE

  Ponla en frontend-pedidos360/src/environments/environment.ts:

      apiBaseUrl: '$INVOKE',

EOF
