# Defensa EFT · guion para exponer

Doce indicadores, 100% del encargo. Esta guía va **en el orden en que conviene
mostrarlos**, que no es el orden de la rúbrica: primero lo que se ve, después lo
que hay que explicar.

**Antes de empezar:** arranca el stack con `npm start` y espera a que diga
*"Todo arriba"*. Tarda entre 8 y 15 minutos. **No lo arranques delante del
profesor.**

---

## Los pesos, para saber dónde pelear

| # | Indicador | Peso |
|---|---|---|
| 10 | docker-compose: **3 nodos Zookeeper + 3 brokers** | **15%** |
| 7 | Microservicios ↔ colas (escribir y leer) | **12%** |
| 1 | Backend completo y sin errores | 11% |
| 11 | Microservicios ↔ tópicos Kafka | 10% |
| 2 | Frontend completo y sin errores | 9% |
| 6 | Clúster RabbitMQ con docker-compose | 8% |
| 3 | Frontend + IDaaS | 6% |
| 4 | Backend valida JWT | 6% |
| 5 | Backend + base de datos cloud | 6% |
| 8 | DLQ + logs | 6% |
| 9 | Administrador de RabbitMQ | 6% |
| 12 | Administrador de Kafka | 5% |

Los tres primeros suman **38%**. Si el tiempo se acorta, esos no se saltan.

---

# Bloque 1 · Lo que se ve (indicadores 1, 2, 3, 4)

## Abre `http://localhost:4200` y entra con Entra ID

**Qué decir mientras carga el login:**

> "El frontend es Angular 20 con componentes standalone. No tiene usuarios ni
> contraseñas propias: la identidad la delega en Entra ID, que es el IDaaS."

Entra con tu cuenta. En cuanto estés dentro:

> "Lo que acaba de pasar es un flujo OpenID Connect. MSAL redirige a Microsoft,
> Microsoft autentica y devuelve un token. Ese token viaja en cada llamada al
> backend en la cabecera `Authorization: Bearer`."

**→ Indicador 3 (6%) mostrado.**

## Enseña el token

F12 → pestaña **Network** → clic en cualquier petición → **Headers** → busca
`Authorization: Bearer eyJ...`

> "Aquí está. El frontend no decide quién eres: lo decide Microsoft, y el
> backend lo verifica por su cuenta."

Si quieres rematar, copia el token y pégalo en `jwt.io`: se ven los claims
`aud`, `iss`, `roles`.

**→ Indicador 4 (6%) a medias. Para cerrarlo, lo de abajo.**

## Demuestra que el backend REALMENTE valida (esto es lo que puntúa)

Enseñar que el token llega no prueba que se valide. Esto sí:

```bash
curl -i http://localhost:8081/api/orders
```

> "Sin token: **401**. El backend no confía en el frontend."

```bash
curl -i -H "Authorization: Bearer token-inventado" http://localhost:8081/api/orders
```

> "Con un token falso: **401** otra vez. No basta con mandar algo que parezca un
> token: se verifica la firma contra las claves públicas de Microsoft."

**→ Indicador 4 (6%) cerrado.** Esta es la diferencia entre "integra" y
"demuestra que integra".

## Recorre las vistas

Dashboard → Catálogo → Pedidos → Reportes → Auditoría.

> "Las rutas van con *lazy loading*: cada vista es un bundle aparte."

**→ Indicadores 1 y 2 (20%) mostrados.**

---

# Bloque 2 · El de más peso: Kafka con 3 ZooKeeper (indicador 10, 15%)

Este vale más que ningún otro. **No lo cuentes: pruébalo.**

## Primero el archivo

Abre `infra/kafka/compose.yml`. Enseña los servicios `zookeeper1`, `zookeeper2`,
`zookeeper3` y `kafka1`, `kafka2`, `kafka3`.

## Después, que el ensemble está formado

```bash
for n in 1 2 3; do docker exec pedidos360-zookeeper$n sh -c 'echo srvr | nc -w 2 localhost 2181' | grep Mode:; done
```

Sale **un líder y dos seguidores**.

> "Esta línea `Mode:` solo aparece si el nodo está dentro del quórum. Un nodo
> aislado responde *'not currently serving requests'*. O sea que esto no prueba
> que el proceso esté vivo: prueba que el ensemble se formó."

## Y que los brokers están registrados ahí

```bash
docker exec pedidos360-zookeeper1 zookeeper-shell localhost:2181 ls /brokers/ids
```

Sale `[1, 2, 3]`.

## El remate: tira el líder

```bash
docker stop pedidos360-zookeeper3
```

Espera 3 segundos y repite el bucle del `Mode:`. **Hay un líder nuevo.**

```bash
docker exec pedidos360-kafka1 kafka-topics --bootstrap-server localhost:29092 \
  --create --topic prueba.defensa --partitions 3 --replication-factor 3
```

> "Kafka sigue creando tópicos con replicación 3 **con un nodo de ZooKeeper
> caído**. Eso es lo que compran los tres nodos."

Devuélvelo:

```bash
docker start pedidos360-zookeeper3
```

**→ Indicador 10 (15%) cerrado con prueba, no con palabras.**

### La pregunta que te van a hacer: *"¿por qué tres y no uno?"*

> "ZooKeeper decide por mayoría estricta. La tolerancia de N nodos es
> `(N-1)/2` redondeado hacia abajo. Con uno, tolera cero caídas: es un punto
> único de fallo, y si cae, Kafka se queda sin registro de brokers ni elección
> de controlador aunque los tres brokers sigan vivos. Tres es el mínimo que
> sobrevive a una caída."

| Nodos | Quórum | Tolera |
|---|---|---|
| 1 | 1 | 0 caídas |
| 2 | 2 | 0 caídas |
| **3** | **2** | **1 caída** |
| 5 | 3 | 2 caídas |

> "Y son impares siempre: con 4 el quórum sube a 3, así que sigues tolerando
> solo una caída y tienes una máquina más que se puede romper."

---

# Bloque 3 · Mensajería (indicadores 6, 7, 8, 11)

Son **36% juntos**. Es el bloque más rentable después de ZooKeeper.

## RabbitMQ: el clúster (indicador 6, 8%)

```bash
docker exec pedidos360-rabbit1 rabbitmqctl cluster_status
```

> "Dos nodos en clúster, levantados con `infra/mq/compose.yml`."

**Si preguntan "¿y lo de la nube?":**

> "El mismo compose corrió en una instancia EC2 durante la EP2; el archivo es
> portable y no cambia. Lo que se entrega y se evalúa es el docker-compose."

## Producir y consumir de verdad (indicador 7, 12%)

Crea un pedido desde el frontend. Luego:

```bash
docker exec pedidos360-rabbit1 rabbitmqctl list_queues name messages consumers
```

> "Las colas tienen consumidores enganchados y los mensajes se consumieron.
> Si solo produjéramos, el contador subiría y no bajaría nunca."

## Las DLQ (indicador 8, 6%)

Enseña la cola `.dlq` en la lista anterior, y abre la consola en
`http://localhost:15672`.

> "Un mensaje que falla no se pierde ni bloquea la cola: se reintenta y, si
> sigue fallando, acaba en la *dead letter queue* y queda registrado en el log."

```bash
grep -i "dlq\|dead" .logs/*.log | head -5
```

## Kafka: tópicos (indicador 11, 10%)

```bash
docker exec pedidos360-kafka1 kafka-topics --bootstrap-server localhost:29092 --describe
```

> "Mira: `PartitionCount: 3`, `ReplicationFactor: 3`, y el ISR completo en cada
> partición. ISR son las réplicas sincronizadas."

Y los consumidores:

```bash
docker exec pedidos360-kafka1 kafka-consumer-groups --bootstrap-server localhost:29092 --describe --all-groups
```

> "Dos grupos de consumo, cada uno con su propio offset. Eso es lo que hace que
> el mismo evento lo procesen dos servicios distintos sin pisarse."

---

# Bloque 4 · Los administradores (indicadores 9 y 12, 11%)

## Administrador de Kafka (5%)

En la app: menú lateral → **🌊 Tópicos**.

Crea un tópico desde la interfaz, cambia una configuración (por ejemplo
`retention.ms`), y bórralo.

> "La rúbrica pide creación, modificación y eliminación. Esas tres están aquí."

Intenta borrar `orders.events`: responde **409**.

> "La topología del caso está protegida. Un panel de administración que te deja
> borrar el tópico del que vive el sistema no es una buena herramienta."

## Administrador de RabbitMQ (6%)

Swagger en `http://localhost:8086/swagger-ui.html`.

> "Crea y elimina colas, exchanges y bindings, que es exactamente lo que pide
> el indicador."

Los endpoints requieren un JWT de Admin, así que *Try it out* da 401 sin token
— eso es correcto y se defiende: es el indicador 4 funcionando.

---

# Bloque 5 · Base de datos cloud (indicador 5, 6%)

No hace falta levantar nada: se demuestra con el repositorio y con la nube.

Abre `ms-pedidos360-orders/src/main/resources/application-cloud.yml`.

> "El perfil `cloud` manda la persistencia a PostgreSQL gestionado en Neon.
> Entidades, repositorios y propiedades de conexión, que es lo que pide el
> indicador."

**Y la prueba de que está operativo:**

```bash
npm run start:cloud
```

o, más rápido, enseña los esquemas ya creados en la nube:

| Esquema | Tablas |
|---|---|
| `orders` | `orders`, `order_items` |
| `catalog` | `products` |
| `report` | `order_projection`, `product_sales` |
| `audit` | `audit_events` |

> "Cada microservicio es dueño de su esquema. Compartir una base de datos no es
> compartir una tabla: si todos escribieran en las mismas tablas, no serían
> microservicios independientes."

---

# Si algo se cae en vivo

**La máquina es el riesgo real, no el código.** El stack son 9 contenedores más
8 JVM más Angular.

| Síntoma | Qué decir | Qué hacer |
|---|---|---|
| Un servicio tarda en responder | "Está arrancando, son ocho JVM" | espera, no reinicies |
| Un contenedor sale `unhealthy` | "El healthcheck levanta una JVM entera para responder" | `docker ps` y sigue |
| El frontend no carga | — | pasa al bloque de Kafka por consola |
| Todo va lentísimo | — | cierra el navegador menos una pestaña |

**Preparación la noche anterior:**

1. Cierra todo lo que no necesites. Si la carga pasa de 8 en `uptime`, el stack
   no va a responder a tiempo.
2. `npm start` **con 20 minutos de margen**.
3. Haz el recorrido completo una vez tú solo.
4. **Haz capturas de cada prueba.** Si mañana algo no levanta, enseñas la
   captura y explicas. Es infinitamente mejor que no tener nada.

---

# Las preguntas que más caen

**"¿Por qué microservicios y no un monolito?"**
> "Cada uno escala y se despliega por separado. Si cae notificaciones, los
> pedidos se siguen creando: el evento queda en la cola y se procesa cuando
> vuelve."

**"¿Por qué RabbitMQ y Kafka a la vez? ¿No sobra uno?"**
> "Resuelven cosas distintas. RabbitMQ es una cola de trabajo: un mensaje, un
> consumidor, y cuando se procesa desaparece. Kafka es un registro: el evento se
> queda, y lo leen varios consumidores con su propio offset. Las notificaciones
> van por cola; los eventos de pedido, que los consumen reportes y auditoría a
> la vez, van por tópico."

**"¿Qué pasa si se cae un broker?"**
> "Con replicación 3 y `min.insync.replicas=2`, se sigue escribiendo con uno
> caído. Se para si caen dos, y eso es a propósito: antes de aceptar un dato que
> podría perderse, prefiere rechazar la escritura."

**"¿Dónde está el API Manager / AWS?"**
> "La integración con API Gateway se hizo en la EP1 y está documentada en
> `docs/02-aws-api-gateway.md`. El laboratorio de AWS se reinicia entre
> sesiones, así que hoy demuestro sobre el entorno local, que es el que levanta
> el docker-compose que se entrega."

**"¿Y las pruebas?"**
> "El backend compila entero con `npm run build` y arranca sin errores."
> *(No inventes cobertura de tests que no tienes.)*

---

# Checklist de la mañana

- [ ] `uptime` por debajo de 8
- [ ] `npm start` lanzado con 20 min de margen
- [ ] Dice *"Todo arriba"*
- [ ] `http://localhost:4200` carga y el login funciona
- [ ] El bucle del `Mode:` da 1 líder + 2 seguidores
- [ ] `kafka-topics --describe` muestra RF=3
- [ ] Capturas de todo lo anterior, por si acaso
