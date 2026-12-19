# EP5 — Mensajería y streaming con Apache Kafka

**Informe de evidencias** · Pedidos360 · DSY1107 Desarrollo Cloud Native I

Apache Kafka 7.6.1 (Confluent) con ZooKeeper · Spring Boot 3.5 · Angular 20 ·
Microsoft Entra ID

Repositorio: el enlace entregado en AVA. Todas las evidencias de este informe se
obtuvieron ejecutando el sistema, no leyendo el código.

---

## 1. Arquitectura del flujo de eventos

```
                                    orders.events       3 particiones · RF 3
  Angular ──► API Gateway ──► BFF ──┬──► ─────────────► pedidos360-report  → KPIs
   (MSAL)      (JWT Entra)          │                    (3 consumidores)
                                    │
                                    │   audit.timeline   3 particiones · RF 3
                                    └──► ─────────────► pedidos360-audit   → timeline
                                                         (3 consumidores)
                    OrderService                  ┌──► orders.events.DLT
                    (productor)                   └──► audit.timeline.DLT
```

| Componente | Clase / artefacto |
|---|---|
| Modelo del evento | `OrderEventPayload` + `EventEnvelope<T>` (records con Bean Validation) |
| Productor | `OrderService.publishStatusEvent()` → `DefaultDomainEventPublisher` |
| Configuración del productor | `KafkaProducerConfig` |
| Configuración del consumidor | `KafkaConsumerConfig` |
| Topología | `KafkaTopicsConfig` |
| Consumidores | `OrdersEventsListener` → `ReportProjector` · `AuditTimelineListener` → `AuditRecorder` |
| Administrador | `ms-pedidos360-kafkaadmin` (puerto 8087) |
| Pantalla de administración | `/admin-topicos` (rol Admin) |

La clave de partición es el **id del pedido**: todos los eventos de un mismo
pedido caen en la misma partición y por lo tanto se consumen en orden.

---

## 2. Entorno (Docker)

`infra/kafka/compose.yml` levanta un **ensemble de tres nodos de ZooKeeper**,
**tres brokers** y Kafka UI.

```
docker compose -f infra/kafka/compose.yml up -d
```

Brokers registrados en ZooKeeper:

```
$ docker exec pedidos360-zookeeper1 zookeeper-shell localhost:2181 ls /brokers/ids
[1, 2, 3]
```

Con un solo broker el factor de replicación solo puede ser 1, y con RF=1 no hay
tolerancia a fallos. Con tres se puede usar RF=3 y `min.insync.replicas=2`: el
clúster sigue aceptando escrituras con un broker caído.

---

## 3. Configuración del cliente Kafka

Al arrancar, los microservicios registran la configuración efectiva:

```
KafkaProducerConfig : Productor Kafka: batch=32KB linger=20ms compression=snappy buffer=64MB
KafkaConsumerConfig : Listener Kafka: concurrencia=3 reintentos=3 con backoff exponencial, luego .DLT
```

| Propiedad | Valor | Por qué |
|---|---|---|
| `batch.size` | 32 KB | agrupa antes de enviar (guía 3.3.2) |
| `linger.ms` | 20 ms | espera a llenar el lote |
| `compression.type` | snappy | el JSON repite nombres de campo y comprime muy bien |
| `buffer.memory` | 64 MB | amortigua si el broker se cae |
| `acks` | all | con `min.insync.replicas=2`, confirma solo con dos copias |
| `enable.idempotence` | true | el broker descarta duplicados de red por nº de secuencia |
| `max.poll.records` | 100 | lotes cortos, commits frecuentes |
| `concurrency` | 3 | igual al nº de particiones (guía 3.3.1) |

La configuración se construye **sobre** `KafkaProperties`, es decir sobre el
`application.yml`, y el tuning se superpone. Construir el mapa desde cero, como
hace el ejemplo de la guía 3.3.2, habría borrado `acks=all` y la idempotencia.

---

## 4. Topología de tópicos

```
$ GET /api/kafkaadmin/topics

orders.events        part=3 RF=3 ret=7d   policy=delete          minISR=2  ISR=ok
audit.timeline       part=3 RF=3 ret=30d  policy=compact,delete  minISR=2  ISR=ok
orders.events.DLT    part=3 RF=3 ret=30d  policy=delete          minISR=2  ISR=ok
audit.timeline.DLT   part=3 RF=3 ret=30d  policy=delete          minISR=2  ISR=ok
```

Cada flujo tiene los parámetros que le corresponden, y la política de retención
expresa para qué sirve el tópico:

- **`orders.events`, 7 días, `delete`.** Flujo de trabajo. Reportería lo relee
  para reconstruir KPIs, pero pasada una semana el detalle solo cuesta disco.
- **`audit.timeline`, 30 días, `compact,delete`.** La compactación conserva el
  último evento de cada pedido indefinidamente: aunque venza la retención, el
  estado final sigue ahí. Para auditar basta la foto final.
- **Los DLT, 30 días.** Más que el flujo principal a propósito: son justo los
  mensajes que alguien va a querer investigar.

Todos llevan además `retention.bytes` de 512 MB por partición, como techo de
disco independiente del tiempo. Se aplica el límite que se cumpla primero.

Detalle de particiones de `orders.events`:

```
partición 0: líder 3, réplicas [3,1,2], ISR [3,1,2]
partición 1: líder 1, réplicas [1,2,3], ISR [1,2,3]
partición 2: líder 2, réplicas [2,3,1], ISR [2,3,1]
```

Los líderes repartidos entre los tres brokers son `queue_master_locator` y el
reparto automático de Kafka trabajando.

---

## 5. Productores y consumidores con DTO tipados

El payload de los eventos es un **record validado**, no un `Map<String,Object>`:

```java
public record OrderEventPayload(
        @NotBlank String orderId,
        @NotBlank String customer,
        @NotBlank String status,
        @NotNull @PositiveOrZero BigDecimal total,
        @NotNull @PositiveOrZero Integer itemCount,
        @NotNull Instant createdAt,
        @Valid List<OrderLine> items,
        @PositiveOrZero Long leadTimeMinutes,
        String reason) { ... }
```

Un mapa compila siempre, pero traslada el contrato al consumidor: cada uno
adivina las claves, castea los tipos y decide qué hacer si falta algo. Con tres
consumidores el mismo error se repite tres veces y no lo descubre nadie hasta
producción. Con un record el contrato está escrito una vez, lo verifica el
compilador, y Jackson falla al deserializar en vez de entregar un `null`.

El efecto se midió: `ReportProjector` pasó de **140 a 83 líneas** al desaparecer
los *helpers* de casteo con valor por defecto.

El envelope es genérico y el tipo dice de qué canal se trata:

- `EventEnvelope<OrderEventPayload>` — eventos de Kafka, un esquema canónico.
- `EventEnvelope<Map<String,Object>>` — comandos de RabbitMQ, forma por flujo.

En el consumidor el tipo genérico no cabe en una propiedad de texto, así que se
construye el `JavaType` a mano. Sin eso Jackson devolvería un `LinkedHashMap` y
el record quedaría con los campos en null — el agujero que el DTO viene a tapar.

---

## 6. Prueba end-to-end

Se publicaron cuatro mensajes en `orders.events`: dos válidos del mismo pedido,
uno con el payload inválido y uno con el JSON corrupto.

### 6.1 Eventos válidos — orden garantizado por clave

```
[report] OrderCreated   pedido=PED-001 particion=1 offset=0
[report] OrderDelivered pedido=PED-001 particion=1 offset=1
```

Los dos eventos del mismo pedido cayeron en la **misma partición** con offsets
crecientes. Sin la clave de partición, `OrderDelivered` podría haberse procesado
antes que `OrderCreated`.

Proyección resultante en reportería:

```
$ GET /api/report/kpis
pedidos=1  entregados=1  ingresos=15990  leadTime=10min
```

El `leadTime` salió del campo `leadTimeMinutes` del DTO: prueba de que el record
se deserializó completo.

### 6.2 Payload inválido — validación

Mensaje sin `orderId` y con `total: -5`:

```
WARN   Intento 1 fallido en orders.events-1@2:
       validacion: payload.orderId (orderId es obligatorio),
                   payload.total (total no puede ser negativo)
ERROR  Fallo definitivo en orders.events-1@2, enviado a orders.events.DLT
```

**Un solo intento, no tres.** Los fallos de validación están marcados como no
reintentables: reintentar un dato inválido devuelve el mismo dato inválido, así
que va directo a la DLT y el consumidor sigue con el siguiente. Eso es evitar el
bloqueo de cabeza de línea.

### 6.3 JSON corrupto — *poison pill*

```
WARN   Intento 1 fallido en orders.events-2@0:
       JsonParseException: Unexpected character ('e' (code 101))...
ERROR  Fallo definitivo en orders.events-2@0, enviado a orders.events.DLT
```

El `ErrorHandlingDeserializer` es lo que hace esto posible. Sin él la
deserialización falla **antes** de entrar al listener, el consumidor reintenta el
mismo mensaje para siempre y bloquea la partición completa.

### 6.4 Contenido del Dead Letter Topic

```
$ kafka-console-consumer --topic orders.events.DLT --from-beginning --property print.key=true

PED-ROTO   "e2VzdG8gbm8gZXMganNvbg=="
PED-BAD    {"type":"OrderCreated","eventId":"ev-bad-1",...}
```

El corrupto se conserva como bytes crudos porque no se pudo deserializar: la
evidencia no se pierde. Spring añade además cabeceras con el tópico original, la
partición, el offset y el stacktrace.

**Los KPIs no se contaminaron**: siguen marcando un solo pedido.

---

## 7. Consumer groups

```
$ GET /api/kafkaadmin/consumer-groups

pedidos360-report   Stable   miembros=3   lagTotal=0
pedidos360-audit    Stable   miembros=3   lagTotal=0
```

Dos grupos distintos leen los mismos eventos sin quitárselos: cada uno lleva su
propio offset. Si auditoría se cae una hora, al volver se pone al día sola y
reportería ni se entera. Con una cola eso es imposible — el primero que consume
se lleva el mensaje.

Los **3 miembros** por grupo son la concurrencia: tres hilos, una partición cada
uno. Es la regla de oro de la guía 3.3.1 — el paralelismo máximo de un grupo es
igual a su número de particiones.

El **consumer lag** es la métrica de salud del pipeline:

```
lag = LogEndOffset − CurrentOffset

lag ≈ 0            al día, tiempo real
lag creciendo      el productor va más rápido que el consumidor
lag alto y quieto  el consumidor se cayó o está atascado
```

---

## 8. Microservicio administrador de Kafka

`ms-pedidos360-kafkaadmin`, puerto 8087, con `AdminClient` — el mismo protocolo
nativo que usa la CLI `kafka-topics`, sin shell ni HTTP de por medio.

Ciclo de vida completo ejecutado:

```
crear            HTTP 201   demo.verificacion  part=3 RF=3
cambiar config   HTTP 200   ret=24h  policy=delete   ← la policy sobrevive al PATCH parcial
ampliar          HTTP 200   6 particiones
reducir          HTTP 409   Kafka solo permite aumentar
borrar sistema   HTTP 409   topología protegida
borrar demo      HTTP 200
borrar grupo del sistema  HTTP 409
borrar grupo vacío        HTTP 200
```

| Decisión | Por qué |
|---|---|
| `PATCH` y no `PUT` | cambiar `retention.ms` es una modificación **parcial** |
| `incrementalAlterConfigs` | `alterConfigs` reemplaza el conjunto entero y borraría en silencio lo no enviado |
| Solo aumentar particiones | la partición se decide con `hash(key) % n`; cambiar el divisor rompe el orden de lo ya escrito |
| Topología protegida | borrar `orders.events` deja sin datos a reportería y auditoría, y en Kafka no se deshace |

Seguridad verificada:

```
sin token         HTTP 401
token OPERATOR    HTTP 403
token ADMIN       HTTP 200
```

Dos capas: el JWT Authorizer del gateway rechaza tokens inválidos, y
`@PreAuthorize(Roles.HAS_ADMIN)` rechaza tokens válidos sin el rol.

---

## 9. Manejo de errores — las cuatro defensas

Siguiendo la guía 3.3.3, en orden de actuación:

1. **`ErrorHandlingDeserializer`** convierte un JSON corrupto en un registro con
   error en vez de un bucle infinito que bloquea la partición.
2. **`@Valid`** en el listener, habilitado con `registrar.setValidator(...)`.
   Un evento con total negativo no llega nunca al proyector.
3. **Backoff exponencial** (1 s, 2 s, 4 s) y no fijo: si el fallo viene de una
   base de datos saturada, reintentar al mismo ritmo la mantiene saturada. Las
   excepciones permanentes están marcadas como no reintentables.
4. **Dead Letter Topic** con el mensaje original y los metadatos del error.

Más **idempotencia** (`AuditRecorder` comprueba `existsByEventId`; Kafka
garantiza *at-least-once* y puede reentregar) y **logging contextual**: el
`traceId` viaja en las cabeceras —legible aunque el payload no lo sea— y se pone
en el MDC antes de procesar, con `MDC.clear()` después porque los hilos se
reutilizan y un log que miente es peor que no tener log.

---

## 10. Ajustes realizados sobre lo que traen las guías

| Ajuste | Motivo |
|---|---|
| Tres brokers en vez de uno | con RF=1 no hay tolerancia a fallos (guía 3.3.1) |
| El tuning se superpone a `KafkaProperties` | el ejemplo de la 3.3.2 arma el mapa desde cero y perdería `acks=all` |
| Destino del DLT fijado explícitamente | Spring usa `-dlt` por defecto; los tópicos declarados con 30 días quedaban vacíos y los reales heredaban los 7 del broker |
| Espera de propagación tras crear un tópico | `createTopics()` vuelve antes de que todos los brokers tengan la metadata, y la API devolvía 404 sobre una creación correcta |
| Durabilidad centralizada en `KafkaProducerConfig` | estaba duplicada en tres `application.yml` y el productor del DLT se había quedado sin `acks=all` |
| Causa raíz en los logs de error | Spring envuelve el fallo en una excepción cuyo mensaje es siempre el mismo y no sirve para diagnosticar |

Los dos primeros de la lista son decisiones de diseño; los cuatro siguientes son
errores que solo aparecieron al ejecutar el sistema contra el clúster real.
