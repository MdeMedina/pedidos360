# Defensa EFT · guion para exponer

Verificado el 19 de diciembre de 2026 sobre la infraestructura real.
Todo lo que aparece aquí se probó y funcionó; no hay ningún paso a ciegas.

## Las direcciones que vas a usar

| Qué | Dónde |
|---|---|
| La aplicación | http://localhost:4200 |
| API Gateway (AWS) | https://qvz55cb46b.execute-api.us-east-1.amazonaws.com |
| Consola de RabbitMQ | http://100.54.25.167:15672 · **pedidos360 / pedidos360** |
| Consola de Kafka | http://18.209.63.131:8090 |
| Entrar a ec2-kafka | `ssh -i ~/pedidos360-key.pem ec2-user@18.209.63.131` |
| Entrar a ec2-mq | `ssh -i ~/pedidos360-key.pem ec2-user@100.54.25.167` |

El front corre en tu máquina y el backend entero en AWS. **No es un atajo:**
Entra ID solo acepta `localhost` como redirect URI de una SPA, así que esa es
la arquitectura correcta y conviene decirlo tú antes de que lo pregunten.

## Los pesos, para saber dónde pelear

| # | Indicador | % |
|---|---|---|
| 10 | **ZooKeeper 3 nodos + 3 brokers** | **15** |
| 7 | Microservicios ↔ colas | 12 |
| 1 | Backend | 11 |
| 11 | Microservicios ↔ tópicos | 10 |
| 2 | Frontend | 9 |
| 6 | Clúster RabbitMQ | 8 |
| 3 · 4 · 5 · 8 · 9 | IDaaS · JWT · BD cloud · DLQ · Admin Rabbit | 6 c/u |
| 12 | Admin Kafka | 5 |

El indicador 10 vale **el triple** que varios otros. Si vas corto de tiempo,
sacrifica cualquier otra cosa antes que la demostración de tolerancia a fallos.

---

# Antes de empezar · 10 minutos

```bash
cd "/Users/MiguelMedina/Desktop/Duoc/Desarrollo Cloud Native/EV 1/pedidos360"
bash scripts/start-all.sh --entra
```

Eso levanta el front y los servicios locales. El backend de AWS ya está arriba.
Comprueba estas cuatro cosas y no sigas hasta que las cuatro pasen:

```bash
curl -s -o /dev/null -w "gateway  %{http_code}\n" https://qvz55cb46b.execute-api.us-east-1.amazonaws.com/actuator/health
curl -s -o /dev/null -w "sin token %{http_code}\n" https://qvz55cb46b.execute-api.us-east-1.amazonaws.com/api/orders
curl -s -o /dev/null -w "front    %{http_code}\n" http://localhost:4200
curl -s -o /dev/null -w "rabbit   %{http_code}\n" http://100.54.25.167:15672
```

Esperado: **200 · 401 · 200 · 200 · 200**. El 401 no es un error: es el gateway
rechazando una petición sin token, que es justo lo que debe hacer.

> Si el gateway no responde, el laboratorio se reinició. Pega las credenciales
> nuevas en `~/.aws/credentials` y corre `bash scripts/aws-gateway.sh`, que
> te dará una URL nueva para poner en `environment.ts`.

---

# Bloque 1 · La aplicación · indicadores 1, 2, 3, 4 (32%)

## Entra con Entra ID (indicador 3 · 6%)

Abre `localhost:4200`. Te manda a la pantalla de Microsoft.

**Qué decir:** *"El frontend no tiene usuarios ni contraseñas propias. Delega
la identidad en Entra ID, que es el IDaaS. Lo que vuelve es un access token
firmado por Microsoft."*

Entra con tu cuenta de administrador.

## Enseña que el backend valida de verdad (indicador 4 · 6%)

Esto es lo que puntúa, no el login. En una terminal:

```bash
curl -i https://qvz55cb46b.execute-api.us-east-1.amazonaws.com/api/orders
```

**401**, y en las cabeceras `WWW-Authenticate: Bearer`.

```bash
curl -i https://qvz55cb46b.execute-api.us-east-1.amazonaws.com/api/orders -H "Authorization: Bearer token.falso.aqui"
```

**401** otra vez.

**Qué decir:** *"El API Gateway tiene un JWT Authorizer configurado contra el
tenant. Verifica la firma contra las claves públicas de Microsoft, el emisor y
la audiencia. Un token inventado no pasa, y el microservicio ni se entera:
la petición nunca llega."*

## Demuestra la autorización por rol (indicadores 1 y 2)

Con el administrador ves los siete menús: Dashboard, Pedidos, Catálogo,
Reportería, Auditoría, Colas y Tópicos.

Cierra sesión y entra con la cuenta **cliente**. Desaparecen Reportería,
Auditoría, Colas y Tópicos.

**Qué decir:** *"El menú es solo la pista visual. La decisión real la toma el
backend."* Y lo pruebas:

```bash
curl -i https://qvz55cb46b.execute-api.us-east-1.amazonaws.com/api/report/kpis -H "Authorization: Bearer <token-del-cliente>"
```

**403**, no 404: el usuario está autenticado pero no autorizado. Esa diferencia
entre 401 y 403 es exactamente lo que el profesor quiere oír.

## Crea un pedido

Vas a Pedidos → nuevo pedido, eliges productos del catálogo y lo guardas.
Déjalo hecho: lo necesitas en los tres bloques siguientes.

---

# Bloque 2 · Base de datos cloud · indicador 5 (6%)

El pedido que acabas de crear está en **PostgreSQL gestionado en Neon**, no en
una base local.

Enséñalo en la consola de Neon, o con un comando:

```bash
bash scripts/ver-neon.sh
```

Imprime tres cosas: que el servidor es **PostgreSQL 18.7 en aarch64** (o sea,
no es tu máquina), los **cuatro esquemas** con sus tablas, y los últimos
pedidos con el que acabas de crear.

**Qué decir:** *"Cada microservicio tiene su propio esquema dentro de la misma
base gestionada: orders, catalog, report y audit. Se aísla el dato de cada uno
sin pagar cuatro bases."*

---

# Bloque 3 · RabbitMQ · indicadores 6, 7, 8, 9 (32%)

## El clúster (indicador 6 · 8%)

```bash
ssh -i ~/pedidos360-key.pem ec2-user@100.54.25.167
docker exec pedidos360-rabbit1 rabbitmqctl cluster_status | grep -A4 "Running Nodes"
```

Salen **rabbit@rabbit1** y **rabbit@rabbit2**.

## Los microservicios hablando por colas (indicador 7 · 12%)

Es el segundo indicador más pesado. Abre la consola en
`http://100.54.25.167:15672` (**pedidos360 / pedidos360**) → pestaña **Queues**.

Seis colas, cada una con **1 consumidor**:

```
q.cmd.email      q.cmd.email.dlq
q.cmd.invoice    q.cmd.invoice.dlq
q.cmd.kitchen    q.cmd.kitchen.dlq
```

Crea otro pedido en la app mientras el profesor mira la consola: verás subir el
contador de mensajes y bajar enseguida, porque el consumidor los procesa.

**Qué decir:** *"El servicio de pedidos no llama a notificaciones. Publica un
comando y sigue. Si notificaciones estuviera caído, el pedido se crea igual y
el mensaje espera en la cola. Eso es desacoplamiento."*

## Las colas de mensajes muertos (indicador 8 · 6%)

Enseña las tres `.dlq` y explica el recorrido:

**Qué decir:** *"Un mensaje que falla se reintenta. Si agota los reintentos no
se pierde ni bloquea la cola: va a su DLQ, donde queda para inspección. Sin
esto, un mensaje envenenado para el consumidor entero."*

## La consola de administración (indicador 9 · 6%)

`http://100.54.25.167:15672` · usuario **pedidos360**, clave **pedidos360**.

> No es admin/admin. Son las credenciales de `RABBITMQ_DEFAULT_USER` del
> compose, las mismas que usan los microservicios para conectarse.

Recorrido, en este orden:

| Pestaña | Qué señalar |
|---|---|
| **Overview** | Abajo, **Nodes**: `rabbit@rabbit1` y `rabbit@rabbit2`, los dos en verde. Ahí se ve el clúster de un vistazo |
| **Connections** | Una conexión por microservicio productor o consumidor |
| **Exchanges** | El exchange de comandos y sus bindings a las tres colas |
| **Queues** | Las seis colas con su columna **Consumers** a 1 |

El momento bueno: deja **Queues** abierto, crea un pedido en la app y que el
profesor vea subir y bajar el contador en vivo.

Enseña también la vista **Colas** dentro de tu propia aplicación: consume la
API de gestión de RabbitMQ, así que demuestras que la integraste, no que
abriste una consola ajena.

---

# Bloque 4 · Kafka · indicadores 10, 11, 12 (30%)

**Aquí está el 15%. Dale tiempo.**

## El ensemble de tres nodos (indicador 10 · 15%)

```bash
ssh -i ~/pedidos360-key.pem ec2-user@18.209.63.131
for n in 1 2 3; do
  printf "zookeeper$n  "
  docker exec pedidos360-zookeeper$n bash -c "echo srvr | nc localhost 2181" | grep Mode
done
```

Sale **un líder y dos seguidores**.

**Qué decir, y es el detalle que separa un 4 de un 7:** *"Que respondan ya es la
prueba. Un ZooKeeper aislado, sin quórum, no contesta a este comando: responde
'not currently serving requests'. Que los tres digan su rol significa que el
quórum está formado."*

Y los brokers:

```bash
docker exec pedidos360-zookeeper1 zookeeper-shell localhost:2181 ls /brokers/ids
```

Sale **[1, 2, 3]**.

## El remate: tira el líder en vivo

**Probado hoy en esta misma infraestructura. Funciona.**

```bash
docker stop pedidos360-zookeeper3
```

Espera unos quince segundos y vuelve a preguntar quién manda:

```bash
for n in 1 2; do
  printf "zookeeper$n  "
  docker exec pedidos360-zookeeper$n bash -c "echo srvr | nc localhost 2181" | grep Mode
done
```

**zookeeper2 se ha proclamado líder.** Y el clúster sigue trabajando:

```bash
docker exec pedidos360-kafka1 kafka-topics --bootstrap-server localhost:29092 \
  --create --topic prueba.defensa --partitions 3 --replication-factor 3
```

Se crea, con un nodo caído. Devuélvelo:

```bash
docker start pedidos360-zookeeper3
docker exec pedidos360-kafka1 kafka-topics --bootstrap-server localhost:29092 --delete --topic prueba.defensa
```

En unos segundos vuelve como seguidor.

### La pregunta que te van a hacer: *"¿por qué tres y no uno?"*

*"Porque ZooKeeper decide por mayoría estricta. Con tres nodos el quórum son
dos, así que aguanta la caída de uno. Con dos nodos el quórum también son dos:
no aguanta ninguna, y encima duplica el riesgo de que algo falle. Por eso los
ensembles son impares. Con cinco aguantarías dos caídas."*

| Nodos | Quórum | Fallos que tolera |
|---|---|---|
| 1 | 1 | 0 |
| 2 | 2 | 0 |
| **3** | **2** | **1** |
| 5 | 3 | 2 |

## Los tópicos (indicador 11 · 10%)

```bash
docker exec pedidos360-kafka1 kafka-topics --bootstrap-server localhost:29092 --describe --topic orders.events
```

**PartitionCount: 3 · ReplicationFactor: 3 · min.insync.replicas=2**

**Qué decir:** *"Tres réplicas y mínimo dos sincronizadas, con los productores
en acks=all. Un evento solo se da por escrito cuando está en dos brokers, así
que la caída de uno no pierde datos."*

Enseña los cuatro tópicos y los grupos de consumidores:

```bash
docker exec pedidos360-kafka1 kafka-consumer-groups --bootstrap-server localhost:29092 --list
```

Salen **pedidos360-report** y **pedidos360-audit**.

**Qué decir:** *"Dos grupos independientes leen el mismo tópico con sus propios
offsets. Reportería y auditoría procesan cada evento sin estorbarse."*

## La consola de Kafka (indicador 12 · 5%)

`http://18.209.63.131:8090` · sin contraseña.

Verificado hoy: el clúster aparece como **online**, con **3 brokers** y
**62 particiones en línea**.

| Pestaña | Qué señalar |
|---|---|
| **Dashboard** | El clúster `pedidos360` en **Online**, con 3 brokers |
| **Brokers** | Los tres, con su reparto de particiones |
| **Topics** | `orders.events` y `audit.timeline` con sus dos `.DLT` |
| → entra en `orders.events` | **Partitions 3 · Replication Factor 3**, y cada partición con su líder y sus réplicas |
| **Consumers** | `pedidos360-report` y `pedidos360-audit`, cada uno con su lag |

El remate de esta pantalla: *"Dos grupos leen el mismo tópico con offsets
independientes. Si reportería se cae y vuelve, retoma donde iba sin afectar a
auditoría."*

Si creas un pedido con **Topics → orders.events → Messages** abierto, el
evento aparece ahí mismo.

---

# Si algo se cae en vivo

| Síntoma | Qué es | Qué haces |
|---|---|---|
| **Las consolas no cargan, o 503 en Colas/Tópicos** | El lab se detuvo y volvió: cambiaron las IP públicas y quizá la tuya | `bash scripts/aws-reconectar.sh` |
| El gateway no responde | El lab se reseteó de verdad | `bash scripts/aws-gateway.sh`, pega la URL nueva en `environment.ts` |
| `ExpiredToken` en cualquier `aws` | Credenciales caducadas | Pega las nuevas en `~/.aws/credentials` |
| El login no vuelve a la app | Sesión rara en Microsoft | Ventana de incógnito |
| Un contenedor caído en AWS | Se quedó sin levantar | `docker compose --env-file .env up -d` en esa instancia |
| **AWS entero no va** | Lo que sea | Pon `apiBaseUrl: 'http://localhost:8080'` en `environment.ts` y sigue en local: tienes el mismo stack completo |

Esa última fila es tu paracaídas. Pruébalo esta noche una vez para saber que
funciona, y así no lo descubres mañana con el profesor delante.

---

# Las preguntas que más caen

**"¿Por qué un API Gateway y no exponer los microservicios?"**
*"Un solo punto de entrada donde centralizar la autenticación. El JWT se valida
una vez, en el borde. Los microservicios no repiten esa lógica ni quedan
expuestos a internet."*

**"¿Por qué RabbitMQ y Kafka a la vez?"**
*"Resuelven cosas distintas. RabbitMQ enruta comandos a un destinatario que
debe ejecutarlos: enviar un correo, emitir una factura. Kafka es un registro de
eventos que varios consumidores releen a su ritmo, cada uno con su offset. Uno
es 'haz esto', el otro es 'esto ocurrió'."*

**"¿Qué pasa si se cae un broker de Kafka?"**
*"Nada visible. Factor de replicación tres y mínimo dos réplicas sincronizadas:
hay otras dos copias de cada partición y se elige un nuevo líder."*

**"¿Dónde está el estado?"**
*"En PostgreSQL gestionado, fuera de las máquinas. Las instancias son
desechables: puedo recrearlas con los scripts y no se pierde un pedido."*

---

# Checklist de la mañana

```
□ Credenciales del lab frescas en ~/.aws/credentials
□ bash scripts/start-all.sh --entra
□ Las cuatro comprobaciones de arriba: 200 · 401 · 200 · 200
□ La cuenta cliente con el rol Cliente asignado en el portal
□ Cerrar sesión y volver a entrar, para que el token traiga el rol nuevo
□ Consola de RabbitMQ abierta en una pestaña
□ Consola de Kafka abierta en otra
□ Dos terminales con SSH ya conectado: una a ec2-kafka, otra a ec2-mq
□ Un pedido creado de antes, por si la demo en vivo falla
```

Las dos terminales con SSH ya abierto te ahorran el momento incómodo de
teclear la conexión mientras todos miran.
