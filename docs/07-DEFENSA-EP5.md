# Defensa EP5 · Streaming y analítica con Kafka

Los nueve indicadores de la pauta: qué los cumple, en qué archivo, y qué decir.

La entrega de la EP5 es **solo código por GitHub** — *"Copiar los enlaces de los
repositorios de Github a AVA y enviar copia al correo del docente"*. No pide
desplegar en la nube.

---

## Mapa rápido

| # | Indicador | % | Dónde está |
|---|---|---|---|
| 1 | Configuración completa del cliente Kafka | 12 | `KafkaProducerConfig`, `KafkaConsumerConfig`, `KafkaTopicsConfig`, los `application.yml` |
| 2 | Productores y consumidores con DTO, ambos tópicos | 12 | `OrderEventPayload`, `EventEnvelope<T>` |
| 3 | Microservicio administrador de Kafka | 6 | `ms-pedidos360-kafkaadmin` |
| 4 | Productores con DTO y serializers | 14 | `DefaultDomainEventPublisher`, `OrderService` |
| 5 | Consumidores `@KafkaListener`, lógica separada | 14 | `OrdersEventsListener` → `ReportProjector` |
| 6 | Manejo de errores | 12 | `@Valid`, `ErrorHandlingDeserializer`, backoff, DLT, MDC |
| 7 | Parámetros de administración de tópicos | 12 | `KafkaTopicsConfig`, `infra/kafka/compose.yml` |
| 8 | Consumer groups | 12 | `Messaging.GROUP_*`, `kafka-concurrency` |
| 9 | Administrar tópicos **y consumer groups** | 6 | `KafkaAdminService`, pantalla `/admin-topicos` |

---

## Cómo levantarlo

```bash
docker network create pedidos360-net
docker compose -f infra/kafka/compose.yml up -d    # 3 ZooKeeper + 3 brokers + Kafka UI
docker compose -f infra/mq/compose.yml   up -d     # clúster RabbitMQ de 2 nodos
./scripts/run-local.sh                             # los 8 microservicios
cd frontend-pedidos360 && ng serve
```

| Qué | Dónde |
|---|---|
| Kafka UI | http://localhost:8090 |
| Consolas RabbitMQ | http://localhost:15672 y :15673 |
| Frontend | http://localhost:4200 → **Tópicos** (rol Admin) |
| Swagger del administrador | http://localhost:8087/swagger-ui.html |

---

## P1 · Configuración del cliente Kafka · 12%

> *bootstrap servers, serializers, consumer groups y propiedades avanzadas*

**Productor** — `pedidos360-common/.../messaging/KafkaProducerConfig.java`

```
batch.size        32 KB      agrupa antes de enviar
linger.ms         20 ms      espera a llenar el lote
compression.type  snappy     JSON comprime muy bien: repite los nombres de campo
buffer.memory     64 MB      amortigua si el broker se cae
acks              all        + enable.idempotence (application.yml)
```

Lo que conviene decir: la configuración **se construye sobre**
`KafkaProperties.buildProducerProperties()`, es decir sobre el `application.yml`,
y el tuning se superpone. El ejemplo de la guía 3.3.2 arma el mapa desde cero, y
hacerlo así aquí habría borrado en silencio `acks=all` y `enable.idempotence`,
que son justo las que evitan perder o duplicar eventos.

**Consumidor** — `KafkaConsumerConfig.java`: deserializador tipado,
`max.poll.records=100`, concurrencia 3, backoff exponencial y DLT.

**Tópicos** — `KafkaTopicsConfig.java`: particiones, réplicas y configuraciones
declaradas en código, así la topología nace con la aplicación.

---

## P2 y P4 · DTO tipados y serializers · 12% + 14%

> *estructuras tipadas como DTO*

El payload de los eventos es un **record**, no un `Map`:
`pedidos360-common/.../events/OrderEventPayload.java`

```java
public record OrderEventPayload(
        @NotBlank String orderId,
        @NotBlank String customer,
        @NotBlank String status,
        @NotNull @PositiveOrZero BigDecimal total,
        ...
        @Valid List<OrderLine> items, ...) {}
```

**La pregunta fuerte es por qué.** Un mapa compila siempre, pero traslada el
contrato al consumidor: cada uno adivina las claves, castea los tipos y decide
qué hacer si falta algo. Con tres consumidores, el mismo error de tipeo se
repite tres veces y no lo descubre nadie hasta producción. Con un record el
contrato está escrito una vez, lo verifica el compilador, y Jackson falla al
deserializar en vez de entregar un `null` silencioso.

Se nota en el resultado: `ReportProjector` pasó de 140 líneas a 83, porque
desaparecieron todos los *helpers* de casteo con valor por defecto.

**El envelope es genérico** (`EventEnvelope<T>`) y el tipo dice qué canal es:

- `EventEnvelope<OrderEventPayload>` → eventos de Kafka: un esquema canónico que
  comparten dos tópicos y tres consumidores, así que conviene que lo verifique
  el compilador.
- `EventEnvelope<Map<String, Object>>` → comandos de RabbitMQ: cada comando tiene
  forma propia (un correo lleva destinatario, una comanda lleva líneas) y cada
  consumidor valida lo suyo.

**Serializers**: `JsonSerializer` con `spring.json.add.type.headers: false`, para
que el mensaje sea JSON puro y lo pueda leer un consumidor escrito en otro
lenguaje. En el consumidor, el tipo genérico no cabe en una propiedad de texto,
así que se construye el `JavaType` a mano:

```java
JavaType tipo = objectMapper.getTypeFactory()
        .constructParametricType(EventEnvelope.class, OrderEventPayload.class);
```

Sin eso, Jackson devolvería el payload como `LinkedHashMap` y el record quedaría
con los campos en null: justo el agujero que el DTO viene a tapar.

**Los dos tópicos** se publican desde `OrderService.publishStatusEvent()`:

```java
publisher.publishEvent(Messaging.TOPIC_ORDERS_EVENTS,  order.getId(), envelope);
publisher.publishEvent(Messaging.TOPIC_AUDIT_TIMELINE, order.getId(), envelope);
```

La clave es el `orderId`: garantiza que todos los eventos de un pedido caigan en
la misma partición y se lean **en orden**. Sin ella, `OrderDelivered` podría
procesarse antes que `OrderAccepted`.

---

## P5 · Consumidores con lógica separada · 14%

> *`@KafkaListener` manteniendo la lógica separada de la infraestructura*

| Listener (transporte) | Servicio (negocio) |
|---|---|
| `report/consumer/OrdersEventsListener` | `report/service/ReportProjector` |
| `audit/consumer/AuditTimelineListener` | `audit/service/AuditRecorder` |

Los listeners son deliberadamente delgados: reciben, registran y delegan.
`ReportProjector` **no importa nada de Kafka** — recibe el tipo de evento, cuándo
ocurrió y el payload ya deserializado:

```java
public void apply(String tipoEvento, Instant ocurridoEn, OrderEventPayload payload)
```

Esa frontera es la que permite probarlo con un simple `new`, sin levantar un
broker. Si te preguntan cómo lo testearías, esa es la respuesta.

---

## P6 · Manejo de errores · 12%

> *logging, validación de payloads y control de reintentos*

Las cuatro defensas de la guía 3.3.3, en orden de actuación:

**1 · Deserialización defensiva.** `ErrorHandlingDeserializer` envuelve al
`JsonDeserializer`. Sin él, un JSON corrupto falla **antes** de entrar al
listener, el consumidor reintenta para siempre y bloquea la partición completa:
es la *poison pill* clásica.

**2 · Validación.** `@Valid` en el parámetro del listener, habilitado con
`registrar.setValidator(...)` desde `KafkaListenerConfigurer`. Un evento sin
`orderId` o con total negativo no llega nunca al proyector.

**3 · Reintentos con backoff exponencial** (1s, 2s, 4s), no fijo. Si el fallo
viene de una base de datos saturada, reintentar siempre al mismo ritmo la
mantiene saturada: es la *tormenta de reintentos* de la guía.

Y lo que distingue una respuesta pensada: hay errores que **no se reintentan**.

```java
handler.addNotRetryableExceptions(
        MethodArgumentNotValidException.class,
        DeserializationException.class,
        IllegalArgumentException.class);
```

Un payload inválido es el mismo las tres veces. Va directo a la DLT y el
consumidor sigue con el siguiente, que es el punto de tener DLT.

**4 · Dead Letter Topic.** Agotados los intentos, el mensaje va a
`<tópico>.DLT` con cabeceras que Spring agrega solo: tópico original, partición,
offset, excepción y stacktrace. Nada se pierde en silencio.

**Logging contextual (MDC).** En un sistema asíncrono el stacktrace no sirve
para rastrear: el hilo que procesa no es el que publicó. El `RecordInterceptor`
pone `traceId`, `eventId`, `topic`, `partition` y `offset` en el MDC antes de
procesar, así **todas** las líneas del consumidor los llevan sin pasarlos por
parámetro.

Dos detalles que valen la pena mencionar:

- Se leen de las **cabeceras**, no del cuerpo: siguen disponibles aunque el
  payload no se haya podido deserializar.
- `MDC.clear()` en `afterRecord`. Los hilos se reutilizan, y un MDC sin limpiar
  hace que el próximo mensaje salga con el `traceId` del anterior. Un log que
  miente es peor que no tener log.

**Idempotencia.** Kafka garantiza *at-least-once*: ante un fallo de red en el
ack puede reentregar. `AuditRecorder` comprueba `existsByEventId` antes de
insertar; `ReportProjector` es idempotente por construcción porque hace upsert
del último estado.

---

## P7 · Parámetros de administración de tópicos · 12%

> *retención, cleanup policy, particiones y factor de replicación*

`KafkaTopicsConfig.java`. **Cada flujo tiene los suyos, y eso es lo que hay que
explicar: la política de retención dice para qué sirve el tópico.**

| Tópico | Particiones | RF | Cleanup | Retención | Por qué |
|---|---|---|---|---|---|
| `orders.events` | 3 | 3 | `delete` | 7 d | Flujo de trabajo. A los 7 días ya nadie necesita el detalle. |
| `audit.timeline` | 3 | 3 | `compact,delete` | 30 d | Auditoría. La compactación conserva el **último** evento de cada pedido indefinidamente. |
| `*.DLT` | 3 | 3 | `delete` | 30 d | Mensajes fallidos. Con los 7 días del flujo principal se borrarían justo cuando vas a investigar. |

Además, en todos: `retention.bytes` de 512 MB por partición (techo de disco,
además del límite por tiempo — se aplica el que se cumpla primero) y
`min.insync.replicas=2`.

**`min.insync.replicas=2` junto a `acks=all` es la pareja que importa**: una
escritura se confirma solo cuando la tienen al menos dos brokers. Es lo que
convierte "replicado" en "no se pierde".

En el broker (`infra/kafka/compose.yml`): `KAFKA_LOG_RETENTION_HOURS`,
`KAFKA_DEFAULT_REPLICATION_FACTOR`, `KAFKA_MIN_INSYNC_REPLICAS`,
`KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR`.

> **Por qué tres brokers.** Con uno solo, RF solo puede ser 1, y con RF=1 no hay
> tolerancia a fallos (guía 3.3.1). Con tres, RF=3 y `min.insync.replicas=2`: el
> clúster sigue aceptando escrituras con un broker caído y solo se detiene si
> caen dos.

---

## P8 · Consumer groups · 12%

> *balancear carga o asegurar procesamiento resiliente*

Dos grupos sobre el mismo flujo de eventos:

```
orders.events  ──┬──► pedidos360-report   (KPIs)
                 └──► pedidos360-audit    (línea de tiempo)
```

**La idea de fondo**: cada grupo lleva su propio offset sobre los **mismos**
mensajes. Reportería y auditoría leen todo sin quitárselo la una a la otra. Si
auditoría se cae una hora, al volver se pone al día sola y reportería ni se
entera. Con una cola eso es imposible: el primero que consume se lleva el
mensaje.

**Balanceo dentro del grupo**: `kafka-concurrency: 3`, igual al número de
particiones. Es la *regla de oro* de la guía 3.3.1 — el paralelismo máximo de un
consumer group es igual al número de particiones. Con menos hilos se
desaprovechan particiones; con más, los sobrantes quedan ociosos.

Se demuestra en la pantalla **Tópicos** → *Grupos de consumo*: la columna
"reparto de particiones" muestra qué miembro tiene asignada cada una.

---

## P3 y P9 · Microservicio administrador · 6% + 6%

> *crear, actualizar o inspeccionar tópicos **y grupos de consumidores***

`ms-pedidos360-kafkaadmin`, puerto 8087. Usa `AdminClient`, el mismo protocolo
nativo que `kafka-topics`: no hay shell ni HTTP de por medio.

| Operación | Endpoint |
|---|---|
| Estado del clúster y brokers | `GET /api/kafkaadmin/cluster` |
| Listar tópicos con particiones, réplicas y configs | `GET /topics` |
| Detalle partición por partición | `GET /topics/{nombre}` |
| Crear | `POST /topics` |
| **Modificar configuración** | `PATCH /topics/{nombre}/config` |
| **Ampliar particiones** | `PATCH /topics/{nombre}/partitions` |
| Eliminar | `DELETE /topics/{nombre}` |
| **Grupos de consumo con lag** | `GET /consumer-groups` |
| Detalle de un grupo | `GET /consumer-groups/{grupo}` |
| Eliminar grupo | `DELETE /consumer-groups/{grupo}` |

Todo con `@PreAuthorize(Roles.HAS_ADMIN)`, igual que el administrador de
RabbitMQ.

**Cuatro cosas que preguntan aquí:**

**¿Por qué PATCH y no PUT?** Cambiar `retention.ms` es una modificación
**parcial** de un recurso existente. Con PUT habría que mandar la configuración
completa cada vez.

**¿Por qué `incrementalAlterConfigs` y no `alterConfigs`?** El segundo está
obsoleto porque reemplaza el conjunto entero: con él, cambiar `retention.ms`
devolvería `cleanup.policy` a su valor por defecto en silencio.

**¿Por qué solo se pueden aumentar las particiones?** No es capricho de la API:
la partición de un mensaje se decide con `hash(key) % numParticiones`. Cambiar
el divisor rompe la garantía de orden por clave de los mensajes **ya escritos**.
Aumentar la rompe solo hacia adelante; reducir obligaría a mover datos ya
persistidos.

**¿Qué pasa si intentas borrar `orders.events`?** Responde **409**. Hay una
topología protegida: los dos tópicos del Caso 0, sus DLT y los grupos de los
microservicios. Un administrador capaz de destruir el sistema que administra no
es una herramienta, es un accidente esperando — y en Kafka borrar un tópico no
se deshace.

**El consumer lag está en el detalle de cada grupo**, que es lo que convierte
este endpoint en algo útil y no en un listado:

```
lag = LogEndOffset − CurrentOffset

lag ≈ 0            al día, tiempo real
lag creciendo      el productor va más rápido que el consumidor
lag alto y quieto  el consumidor se cayó o está atascado
```

---

## Demostración en vivo

**Cadena completa** — en una terminal `docker logs -f pedidos360-report`, en el
navegador Kafka UI:

1. Entra como Admin, ve a *Pedidos*, cambia uno a **ACEPTADO**.
2. En Kafka UI → `orders.events` → *Messages*: aparece el evento con su clave.
3. En los logs: `[report] OrderAccepted pedido=... particion=N offset=M`.
4. En *Consumers*: los dos grupos con lag 0.

**Mismo orden garantizado**: cambia varias veces el estado del mismo pedido y
muestra que todos los eventos caen en la **misma partición** con offsets
crecientes. Esa es la clave de partición haciendo su trabajo.

**Dead Letter Topic**: desde Kafka UI publica en `orders.events` un mensaje con
el payload incompleto, por ejemplo sin `orderId`:

```json
{"type":"OrderCreated","eventId":"demo-1","occurredAt":"2026-12-01T12:00:00Z",
 "aggregateId":"PED-1","payload":{"customer":"demo","status":"CREATED"}}
```

Falta `orderId`, `total`, `itemCount` y `createdAt`. La validación lo rechaza, no
se reintenta y aparece en `orders.events.DLT`. En la pantalla **Tópicos** se ve
el contador del DLT subir.

**Consumer lag en vivo**: detén `report`, cambia tres pedidos de estado, y en la
pantalla **Tópicos** mira cómo sube el lag de `pedidos360-report` mientras el de
`pedidos360-audit` sigue en 0. Vuelve a arrancarlo y se drena solo. Eso muestra
a la vez el lag y la independencia de los grupos.

**Administrador**: en `/admin-topicos` crea `demo.pedidos` con 3 particiones,
cámbiale la retención a 1 día, amplíalo a 6 particiones y bórralo. Refresca
Kafka UI entre cada paso. Después intenta borrar `orders.events` y enseña el 409.
