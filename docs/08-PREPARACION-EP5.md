# Preparación EP5 — desde cero

Esta guía supone que no sabes nada de Kafka. Al final deberías poder levantar el
sistema, comprobar que está sano, explicar cada sigla con un ejemplo, y mostrar
cualquier cosa que te pidan sin buscarla en el momento.

Las otras guías son complementarias: [`07-DEFENSA-EP5.md`](07-DEFENSA-EP5.md)
mapea los nueve indicadores de la pauta y [`INFORME-EP5.md`](INFORME-EP5.md) es
el informe con las evidencias.

---

## 1 · Qué es esto, en una página

**Pedidos360** es un sistema de pedidos: alguien crea un pedido, alguien lo
acepta, lo prepara y lo entrega. Son ocho microservicios, un frontend en Angular
y dos sistemas de mensajería.

Lo que la EP5 evalúa es **solo la parte de Kafka**. Pero te pueden preguntar por
el resto, así que el mapa completo:

```
                        ┌─────────────────────────┐
   Angular :4200 ──────►│  BFF :8080              │  una sola puerta de entrada
                        └───────────┬─────────────┘
                                    │
        ┌───────────────┬───────────┼───────────┬──────────────┐
        ▼               ▼           ▼           ▼              ▼
    orders:8081    catalog:8082  report:8084  audit:8085   notify:8083
        │                                                       ▲
        │  "esto ya pasó"                     "haz esto"        │
        ├──────────► KAFKA ──┬─► report                         │
        │                    └─► audit                          │
        └──────────► RABBITMQ ─────────────────────────────────►┘

   rabbitadmin:8086  → administra RabbitMQ   (EP2)
   kafkaadmin:8087   → administra Kafka      (EP5)
```

**La frase que resume por qué hay dos sistemas de mensajería** —y te la van a
preguntar, porque parece redundante:

> RabbitMQ transporta **comandos**: "manda este correo", "imprime esta comanda".
> Tienen un destinatario y se ejecutan una vez.
> Kafka transporta **eventos**: "el pedido PED-1 pasó a ENTREGADO". No tienen
> destinatario: pasó, y quien le interese que lo lea.

El ejemplo cotidiano: RabbitMQ es el **buzón de tareas** de la oficina — el
primero que toma el papelito se lo lleva y ya nadie más lo hace. Kafka es el
**diario mural** — todos lo leen, el papel sigue pegado ahí, y si llegas tarde
lo lees igual.

---

## 2 · Kafka desde cero

### La idea en tres frases

1. Un **productor** escribe mensajes en un **tópico**.
2. El tópico los guarda en disco en orden, numerados, **sin borrarlos al leerlos**.
3. Los **consumidores** van leyendo y cada uno lleva su propio marcapáginas.

Esa tercera frase es toda la diferencia con una cola. En una cola el mensaje
**se consume**: desaparece. En Kafka el mensaje **se lee**: sigue ahí.

### Cómo se ve en tu app

```
                      orders.events  (3 particiones, 3 réplicas)
                      ┌───────────────────────────────┐
  OrderService ──────►│ P0 │ P1 │ P2                  │
  (al cambiar          └──────┬──────────────┬─────────┘
   el estado de              │              │
   un pedido)                ▼              ▼
                    grupo pedidos360-report   grupo pedidos360-audit
                    → KPIs de reportería      → línea de tiempo
```

Y lo mismo se publica en `audit.timeline`. Son **dos tópicos** porque tienen
vidas distintas: el flujo de trabajo se borra a los 7 días, la auditoría se
compacta y vive 30.

### El recorrido completo de un evento

Esto es lo que conviene tener memorizado, porque sirve para responder media
docena de preguntas distintas:

1. Cambias el estado de un pedido en el frontend.
2. `OrderService.publishStatusEvent()` arma un `OrderEventPayload` (un **record**
   de Java, no un mapa) y lo mete en un `EventEnvelope`.
3. Lo publica en `orders.events` y en `audit.timeline`, **con el `orderId` como
   clave**.
4. El `JsonSerializer` lo convierte a JSON. El productor espera `acks=all`: no
   da por escrito el mensaje hasta que lo tienen al menos dos brokers.
5. Kafka calcula `hash(orderId) % 3` y lo escribe en esa partición.
6. Los dos grupos de consumo lo leen, cada uno a su ritmo.
7. En cada consumidor: se deserializa, se valida con `@Valid`, y si todo va bien
   el *listener* se lo pasa al servicio de negocio.
8. Si algo falla: 3 reintentos con espera creciente y, si sigue fallando, el
   mensaje se va al **Dead Letter Topic**.

---

## 3 · Glosario — las siglas y cómo definirlas en voz alta

La columna del medio es **lo que tienes que decir**. La de la derecha es para
que se te quede.

### Siglas

| Sigla | Qué decir | Ejemplo cotidiano |
|---|---|---|
| **DTO** · *Data Transfer Object* | Una clase con campos fijos y tipados que define el contrato del mensaje. En este proyecto son `records` de Java. | Un **formulario** con casillas fijas, en vez de una hoja en blanco donde cada uno escribe lo que quiere. |
| **DLT** · *Dead Letter Topic* | El tópico donde van los mensajes que no se pudieron procesar tras agotar los reintentos. | La bandeja de **"correo no entregado"**: no se pierde, pero tampoco atasca la salida. |
| **DLQ** · *Dead Letter Queue* | Lo mismo, pero en RabbitMQ (EP2). Son el mismo concepto en dos tecnologías. | — |
| **ISR** · *In-Sync Replicas* | Las réplicas que están efectivamente al día con el líder. Es lo que de verdad mide si una partición está sana. | De tus tres fotocopias del contrato, **cuáles están actualizadas**. Tener tres copias no sirve si dos son viejas. |
| **RF** · *Replication Factor* | Cuántas copias de cada partición hay repartidas entre brokers. Aquí es 3. | Tres fotocopias del contrato, cada una en una oficina distinta. |
| **MDC** · *Mapped Diagnostic Context* | Un mapa de datos que se adjunta al hilo y aparece en **todas** las líneas de log sin pasarlo por parámetro. | El **número de folio** que llevan todas las hojas de un expediente. |
| **BFF** · *Backend For Frontend* | El único backend que conoce el frontend; él reparte hacia los microservicios. | El **mesón de informaciones**: preguntas en un solo lugar y ellos averiguan adentro. |
| **KPI** · *Key Performance Indicator* | Los números del negocio: pedidos, entregados, ingresos, tiempo medio. Es lo que produce `report`. | — |
| **JWT** · *JSON Web Token* | El token firmado que lleva quién eres y qué rol tienes. Viene de Entra ID (EP1). | El **brazalete** de un evento: lo revisan en la puerta y después solo lo miran. |
| **API** · *Application Programming Interface* | El conjunto de endpoints por los que un programa habla con otro. | — |
| **AMQP** | El protocolo de RabbitMQ. Se menciona solo para contrastar: Kafka usa su propio protocolo binario. | — |
| **ACK** · *acknowledgement* | La confirmación de que un mensaje se recibió o se procesó. | El **"visto"** de WhatsApp. |

### Conceptos de Kafka

| Concepto | Qué decir | Ejemplo cotidiano |
|---|---|---|
| **Broker** | Cada servidor del clúster de Kafka. Aquí hay tres. | Cada **sucursal** de correos. |
| **Controlador** | El broker que además coordina: asigna particiones y elige líderes. Hay uno solo y se elige entre ellos. | La sucursal que además **lleva el registro** de qué va a dónde. |
| **ZooKeeper** | El servicio que guarda quién está vivo y quién manda. Kafka 7.6 todavía lo usa. Aquí son **tres nodos**, no uno. | El **libro de actas** del clúster. |
| **Ensemble / quórum** | El conjunto de nodos de ZooKeeper. Decide por mayoría estricta: la tolerancia de N nodos es `floor((N-1)/2)`, así que 3 toleran 1 caída y 1 no tolera ninguna. Por eso son siempre impares. | Un **tribunal de tres jueces**: con dos presentes hay sentencia; con un solo juez, si se enferma no hay juicio. |
| **Tópico** | El canal con nombre donde se publican los mensajes. Aquí: `orders.events` y `audit.timeline`. | El **grupo de WhatsApp** del edificio: quien entra después puede leer lo anterior. |
| **Partición** | Cada tópico se divide en partes para poder leerlo en paralelo. El orden se garantiza **dentro** de cada partición, no entre ellas. | Las **tres cajas** del supermercado: tres filas en paralelo, pero cada fila respeta su propio orden. |
| **Clave de partición** | El valor que decide en qué partición cae un mensaje: `hash(clave) % particiones`. Aquí la clave es el `orderId`. | En el Registro Civil te mandan a una ventanilla **según tu apellido**: todos los "Medina" siempre a la misma, así se atienden en orden. |
| **Offset** | El número correlativo de un mensaje dentro de su partición. Nunca se repite ni retrocede. | El **número de página**. |
| **Consumer group** | Un conjunto de consumidores que comparten un marcapáginas. Dos grupos distintos leen los **mismos** mensajes sin quitárselos. | Los **perfiles de Netflix**: mismo catálogo, cada perfil con su propio "seguir viendo". |
| **Consumer lag** | `offset final − offset actual`. Cuántos mensajes le faltan al consumidor por procesar. | Los **capítulos que te faltan** de una serie que sigue estrenando. Si estrenan más rápido de lo que ves, el lag crece. |
| **Líder de partición** | El broker que atiende las lecturas y escrituras de esa partición. Los demás solo copian. | La oficina **principal** de ese trámite; las otras guardan respaldo. |
| **Retención** | Cuánto tiempo (o cuántos bytes) se guardan los mensajes antes de borrarlos. | Las grabaciones de la **cámara de seguridad**: se borran a los 7 días. |
| **Cleanup policy `delete`** | Borra por antigüedad. | — |
| **Cleanup policy `compact`** | Conserva **el último** mensaje de cada clave, para siempre. | La **libreta de direcciones**: no guardas todos los teléfonos que tuvo un contacto, guardas el actual. |
| **`acks=all`** | El productor no da por escrito el mensaje hasta que lo confirman todas las réplicas en sincronía. | No das el documento por entregado hasta que **te lo firman**. |
| **`min.insync.replicas=2`** | Mínimo de réplicas que deben tenerlo para aceptar la escritura. Junto a `acks=all` es lo que convierte "replicado" en "no se pierde". | No das el trámite por hecho hasta que **al menos dos oficinas** lo tienen. |
| **Idempotencia** | Que procesar el mismo mensaje dos veces dé el mismo resultado que procesarlo una. Hace falta porque Kafka garantiza *at-least-once*. | Apretar el botón del **ascensor** diez veces: el ascensor viene una vez. |
| **Poison pill** | Un mensaje que el consumidor no puede deserializar y que, sin defensa, se reintenta para siempre y **bloquea la partición entera**. | La **hoja arrugada** que atasca la impresora: hasta que no la sacas, nadie imprime nada. |
| **Backoff exponencial** | Reintentar esperando cada vez más: 1 s, 2 s, 4 s. | Si no te contestan el teléfono no llamas cada segundo; **esperas cada vez más**. |
| **Serializer / Deserializer** | Convertir el objeto a bytes para mandarlo, y volver a armarlo al llegar. Aquí es JSON. | **Desarmar un mueble** para que quepa en el auto y armarlo al llegar. |
| **AdminClient** | La API oficial de Kafka para administrar el clúster. Es la que usa `kafka-topics` por dentro. | El **control remoto oficial**, no un truco por la puerta de atrás. |

---

## 4 · Qué tienes que tocar — arranque paso a paso

Hazlo **al menos una vez completo antes** de la evaluación, cronometrado. Desde
cero toma entre 4 y 6 minutos: casi todo es esperar a que los brokers formen el
clúster.

```bash
cd "/Users/MiguelMedina/Desktop/Duoc/Desarrollo Cloud Native/EV 1/pedidos360"
```

**1 · Docker Desktop abierto.** Si no, nada de lo que sigue funciona.

**2 · La red compartida** (solo la primera vez; si ya existe, da error y no pasa nada):

```bash
docker network create pedidos360-net
```

**3 · Los dos clústeres** — Kafka levanta 3 ZooKeeper + 3 brokers**:**

```bash
docker compose -f infra/kafka/compose.yml up -d
```

```bash
docker compose -f infra/mq/compose.yml up -d
```

**4 · Espera a que los tres brokers estén sanos** — no sigas antes:

```bash
docker ps --filter name=pedidos360-kafka --format "{{.Names}}\t{{.Status}}"
```

Los tres deben decir `healthy`. Si uno dice `starting`, espera; si dice
`unhealthy` después de dos minutos, mira sus logs.

Y el ensemble de ZooKeeper, que debe dar **un líder y dos seguidores**:

```bash
for n in 1 2 3; do docker exec pedidos360-zookeeper$n sh -c 'echo srvr | nc -w 2 localhost 2181' | grep Mode:; done
```

Si alguno responde «not currently serving requests», ese nodo no entró al
quórum.

**5 · Los ocho microservicios:**

```bash
./scripts/run-local.sh
```

**6 · El frontend:**

```bash
cd frontend-pedidos360 && ng serve
```

### Si algo quedó de una sesión anterior

El error más caro que puedes tener es un contenedor viejo ocupando el puerto, o
un ZooKeeper reutilizado con metadatos antiguos: los tópicos reaparecen con
**RF=1** y ahí se te cae media defensa. Ante la duda, parte limpio:

```bash
docker compose -f infra/kafka/compose.yml down -v
```

El `-v` borra los volúmenes. Es justamente lo que quieres: metadatos frescos.

---

## 5 · Qué tienes que comprobar

Cinco comprobaciones. Si las cinco pasan, el sistema está presentable.

**1 · Tres brokers y un controlador.**
Panel **Tópicos** → tarjeta *Brokers*: tres filas, una con la insignia
**Controlador**. La tarjeta KPI *Brokers* debe decir `3`.

**2 · Los tópicos con RF=3 y todas las réplicas en sincronía.**
En la tabla *Tópicos*, la columna **Réplicas** debe decir `3` en verde. Haz clic
en `orders.events` y en el detalle, la columna **En sincronía (ISR)** debe
mostrar los tres brokers en cada partición. Si sale en rojo, hay un broker
caído.

> Si la insignia de réplicas sale **roja con un 1**, el tópico se creó contra un
> clúster de un solo broker. Es el síntoma del ZooKeeper reutilizado: baja con
> `-v` y vuelve a levantar.

**3 · Los dos grupos de consumo registrados y con lag 0.**
Tarjeta *Grupos de consumo*: `pedidos360-report` y `pedidos360-audit`, estado
**Stable**, lag total `0`.

> Si no aparece ninguno, es normal **hasta que un consumidor se conecte**. Con
> los microservicios arriba deberían estar.

**4 · La cadena completa funciona.**
Cambia un pedido de estado y mira que suba el contador de mensajes del tópico y
que los KPIs de *Reportería* cambien.

**5 · Nada atascado en los DLT.**
La tarjeta KPI *En DLT* debería decir `0` antes de empezar. Si trae mensajes de
una prueba anterior, no pasa nada, pero sabe qué son antes de que te pregunten.

---

## 6 · Los paneles — qué hay y dónde está

Hay **tres** sitios donde mirar, y conviene tener claro para qué sirve cada uno,
porque si te preguntan algo y abres el que no es, pierdes tiempo.

| Panel | URL | Para qué |
|---|---|---|
| **Tópicos** (dentro de la app) | http://localhost:4200 → menú **🌊 Tópicos** | Lo que **tú construiste**. Es lo que puntúa la pauta. |
| **Kafka UI** | http://localhost:8090 | Herramienta de terceros. Sirve para **ver el contenido** de los mensajes, que tu panel no muestra. |
| **Swagger del administrador** | http://localhost:8087/swagger-ui.html | La misma API de tu panel, en crudo. Útil si quieren ver los códigos HTTP. |

### 6.1 · El panel de la app — `/admin-topicos`

Entra como **Admin**; con cualquier otro rol el menú ni siquiera muestra la
entrada. Está en el menú lateral, al final, con el icono 🌊, debajo de **🐇
Colas** (que es el panel equivalente de RabbitMQ, de la EP2).

De arriba abajo, **todo lo que hay en la pantalla**:

**a) Cabecera.** Título y, arriba a la derecha, el botón **Actualizar**. No hay
refresco automático: si acabas de hacer algo por fuera, pulsa ahí.

**b) Banda de avisos.** Aparecen solos cuando hay algo que mirar:

| Aviso | Qué significa |
|---|---|
| *Hay N mensaje(s) en los Dead Letter Topics* | Hubo eventos que no se pudieron procesar. |
| *N grupo(s) con retraso* | Algún consumidor no da abasto o está caído. |
| *Particiones sin todas sus réplicas en sincronía* | Un broker está caído o atrasado. Te nombra cuáles. |

**c) Las cuatro tarjetas KPI**, en fila:

| Tarjeta | Qué muestra |
|---|---|
| **Brokers** | Cuántos brokers vivos, y debajo el `clusterId`. |
| **Tópicos** | Cuántos, sin contar los internos de Kafka. |
| **Consumer lag** | La suma del lag de todos los grupos. **0 = tiempo real.** |
| **En DLT** | Mensajes acumulados en los Dead Letter Topics. |

**d) Tarjeta "Brokers".** Una fila por broker: ID, host, puerto y rol. El
controlador lleva su propia insignia.

**e) Tarjeta "Tópicos".** La tabla principal. Columnas: nombre (con insignia
`DLT` si lo es, y `sistema` si está protegido), particiones, réplicas, mensajes
aproximados, retención y política de limpieza. A la derecha, el botón
**Eliminar** — que aparece **deshabilitado** en los tópicos del sistema.

> **Haz clic en una fila** y se despliega el detalle partición por partición:
> partición, líder, réplicas, **En sincronía (ISR)**, offset inicial, offset
> final y mensajes. Debajo, las configuraciones propias del tópico.
>
> Esta tabla desplegada es la que conviene mostrar cuando pregunten por
> replicación, por ISR o por orden: está todo ahí.

**f) Tarjeta "Grupos de consumo".** Una fila por grupo: nombre, estado,
miembros, **lag total**, y una tabla interna con el **reparto de particiones** —
qué miembro tiene asignada cada partición, su offset actual sobre el final, y el
lag de esa partición. Botón **Eliminar** a la derecha.

> Esa tabla interna es la prueba visual del balanceo dentro del grupo: con
> `concurrency: 3` y 3 particiones, cada hilo tiene exactamente una.

**g) Abajo, dos formularios lado a lado:**

| **Nuevo tópico** (izquierda) | **Modificar tópico** (derecha) |
|---|---|
| Nombre | Tópico (desplegable con los existentes) |
| Particiones | Retención (días) |
| Factor de replicación | Política de limpieza |
| Retención (días) | → botón **Aplicar configuración** |
| Política de limpieza (`delete` / `compact` / `compact,delete`) | — línea divisoria — |
| → botón **Crear tópico** | Ampliar a N particiones |
| | → botón **Ampliar particiones** |

Los dos campos de la derecha hacen cosas distintas y conviene no confundirlos:
**Aplicar configuración** cambia retención y limpieza; **Ampliar particiones**
cambia el paralelismo. Kafka **solo permite aumentar** el número de particiones.

### 6.2 · Kafka UI — `localhost:8090`

Es la herramienta de Provectus, no la escribiste tú. La necesitas para **una
cosa que tu panel no hace: ver el contenido de los mensajes**.

| Dónde | Para qué |
|---|---|
| **Topics** → `orders.events` → pestaña **Messages** | Ver el JSON de cada evento, su clave, partición y offset. |
| **Topics** → `orders.events.DLT` → **Messages** | Ver el mensaje fallido **y sus cabeceras**: excepción, stacktrace, tópico y offset original. |
| **Topics** → *Produce Message* | Publicar un mensaje a mano. Es como se demuestra el DLT. |
| **Consumers** | Los dos grupos y su lag, vista alternativa a la de tu panel. |
| **Brokers** | Los tres brokers y sus configuraciones efectivas. |

### 6.3 · Swagger — `localhost:8087/swagger-ui.html`

Los diez endpoints de `ms-pedidos360-kafkaadmin`. Sirve si quieren ver los
**códigos de estado**: el `409` al intentar borrar `orders.events`, el `404` de
un tópico que no existe.

> Ojo: la pantalla de Swagger es pública, pero **los endpoints exigen un JWT de
> Admin**. Si pulsas *Try it out* sin pegar el token en *Authorize*, te responde
> `401` — que, bien contado, también es una demostración de que la seguridad
> está puesta.

### 6.4 · El resto de la app que toca Kafka

No todo lo de Kafka está en el panel de Kafka. Si preguntan "y esto para qué
sirve en el negocio", la respuesta está en estas dos pantallas:

- **📈 Reportería** — los KPIs que produce el consumidor `report` leyendo
  `orders.events`. Es el **resultado** del pipeline.
- **🔍 Auditoría** — la línea de tiempo que produce el consumidor `audit`
  leyendo los mismos eventos con su propio grupo. Es la **prueba visible** de
  que dos grupos leen lo mismo sin quitárselo.
- **🧾 Pedidos** — donde cambias el estado y **disparas** los eventos.
- **🐇 Colas** — el panel de RabbitMQ, de la EP2. Mencionarlo solo para el
  contraste.

---

## 7 · Las cinco demostraciones

En este orden. Cada una tarda menos de un minuto y cubre varios indicadores.

**1 · La cadena completa.**
Pedidos → cambia uno a **ACEPTADO** → Kafka UI muestra el evento → los logs de
`report` muestran `particion=N offset=M` → el lag de los dos grupos sigue en 0.

**2 · El orden por clave.**
Cambia **el mismo pedido** tres veces de estado. Muestra en Kafka UI que los
tres eventos cayeron en la **misma partición** con offsets consecutivos. Eso es
la clave de partición haciendo su trabajo: sin ella, "entregado" podría
procesarse antes que "aceptado".

**3 · El Dead Letter Topic.**
Desde Kafka UI → *Produce Message* en `orders.events`, publica esto:

```json
{"type":"OrderCreated","eventId":"demo-1","occurredAt":"2026-12-01T12:00:00Z",
 "aggregateId":"PED-1","payload":{"customer":"demo","status":"CREATED"}}
```

Le faltan `orderId`, `total`, `itemCount` y `createdAt`. La validación lo
rechaza, **no se reintenta** (es un error permanente), y aparece en
`orders.events.DLT`. En tu panel sube el contador *En DLT*. Los KPIs de
reportería **no se contaminan**: ese es el punto.

**4 · El consumer lag en vivo.**
Detén el servicio `report`, cambia tres pedidos de estado, y en tu panel mira
cómo **sube el lag de `pedidos360-report` mientras el de `pedidos360-audit`
sigue en 0**. Vuelve a arrancarlo y se drena solo.

Esta demo es la mejor de todas porque muestra dos cosas a la vez: qué es el lag,
y que los grupos son independientes.

**5 · La administración completa.**
En `/admin-topicos`: crea `demo.pedidos` con 3 particiones → cámbiale la
retención a 1 día → amplíalo a 6 particiones → bórralo. Después intenta borrar
`orders.events` y enseña que el botón está **deshabilitado** y que la API
responde **409**.

---

## 8 · Preguntas que caen, y la respuesta corta

> **¿Por qué Kafka y RabbitMQ si hacen lo mismo?**
> No hacen lo mismo. RabbitMQ transporta comandos con destinatario y se ejecutan
> una vez; Kafka transporta hechos que se quedan guardados y los lee quien
> quiera. Si mañana entra un tercer consumidor de eventos, se suscribe y lee
> todo el historial: con una cola eso es imposible.

> **¿Por qué tres brokers?**
> Con uno, el factor de replicación solo puede ser 1, y con RF=1 no hay
> tolerancia a fallos. Con tres, RF=3 y `min.insync.replicas=2`: el clúster
> sigue aceptando escrituras con un broker caído.

> **¿Por qué un DTO y no un `Map`?**
> Un mapa compila siempre y traslada el contrato al consumidor: cada uno adivina
> las claves y castea los tipos. Con tres consumidores el mismo error de tipeo
> se repite tres veces y nadie lo ve hasta producción. Con un `record` el
> contrato se escribe una vez, lo verifica el compilador, y Jackson falla al
> deserializar en vez de entregar un `null` silencioso.

> **¿Por qué el `orderId` es la clave?**
> Porque garantiza que todos los eventos de un pedido caigan en la misma
> partición, y dentro de una partición el orden está garantizado.

> **¿Por qué tres hilos de concurrencia?**
> Porque hay tres particiones. El paralelismo máximo de un grupo de consumo es
> igual al número de particiones: con menos hilos se desaprovechan, con más los
> sobrantes quedan ociosos.

> **¿Qué pasa si el mismo evento llega dos veces?**
> Kafka garantiza *at-least-once*, así que puede pasar. `AuditRecorder`
> comprueba `existsByEventId` antes de insertar, y `ReportProjector` es
> idempotente por construcción porque hace *upsert* del último estado.

> **¿Por qué hay errores que no se reintentan?**
> Porque un payload inválido es el mismo payload inválido las tres veces.
> Reintentarlo solo gasta tiempo y bloquea la partición. Va directo al DLT y el
> consumidor sigue con el siguiente.

> **¿Por qué `PATCH` y no `PUT`?**
> Cambiar la retención es una modificación parcial de un recurso existente. Con
> `PUT` habría que mandar la configuración completa cada vez.

> **¿Por qué solo se pueden aumentar las particiones?**
> Porque la partición se decide con `hash(clave) % particiones`. Cambiar el
> divisor rompe la garantía de orden de los mensajes **ya escritos**. Aumentar
> la rompe solo hacia adelante; reducir obligaría a mover datos ya persistidos.

> **¿Y si borro un tópico del sistema?**
> No puedes: responde 409. Hay una topología protegida. En Kafka borrar un
> tópico no se deshace, y un administrador capaz de destruir el sistema que
> administra no es una herramienta.

> **¿Cómo testearías el consumidor?**
> Con un `new`. `ReportProjector` no importa nada de Kafka: recibe el tipo de
> evento, cuándo ocurrió y el payload ya deserializado. Esa frontera es
> deliberada.

---

## 9 · Los dos huecos — que los sepas tú antes que ellos

**1 · La base de datos es H2 en memoria, no cloud.** Las instrucciones generales
del caso piden "integración con base de datos cloud". El proyecto tiene 6
entidades y 5 repositorios bien hechos, pero sobre H2. **Ninguno de los nueve
indicadores puntuados de la EP5 toca la base de datos**, así que no cuesta nota
ahí; es deuda contra el enunciado general. Si te lo preguntan, dilo tal cual y
añade que migrarlo es cambiar el `datasource`.

**2 · Hay tres cosas que las guías enseñan y el proyecto no usa**: Kafka
Streams, el generador de carga de la guía 3.3.2 y el endpoint de reprocesamiento
del DLT de la 3.3.3. Ninguna está en la pauta. Si preguntan, la respuesta es que
se evaluó y se dejó fuera deliberadamente, no que se olvidó.
