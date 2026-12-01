package cl.duoc.pedidos360.common.events;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * Envelope comun exigido por el Caso 0 ("Definir un envelope comun: type, eventId,
 * timestamp, traceId, correlationId").
 *
 * Por que un envelope y no el objeto de negocio pelado:
 *  - eventId permite IDEMPOTENCIA: si el broker reentrega el mensaje, el consumidor
 *    reconoce que ya lo proceso y no duplica el efecto (no manda dos correos).
 *  - correlationId agrupa todo lo derivado de una misma accion del usuario.
 *  - traceId permite seguir la peticion entre microservicios en los logs.
 *  - type permite enrutar/deserializar sin adivinar por la forma del payload.
 *
 * POR QUE ES GENERICO
 *
 * Los dos canales llevan cargas de naturaleza distinta y el tipo lo dice:
 *
 *  - EventEnvelope&lt;OrderEventPayload&gt;   los eventos de Kafka. Un unico esquema
 *    canonico que comparten los dos topicos y sus consumidores, asi que conviene
 *    que el compilador lo verifique.
 *
 *  - EventEnvelope&lt;Map&lt;String, Object&gt;&gt;   los comandos de RabbitMQ. Cada comando
 *    tiene forma propia (un correo lleva destinatario, una comanda lleva lineas,
 *    una boleta lleva monto) y cada consumidor valida lo suyo.
 *
 * El generico permite las dos cosas sin duplicar los metadatos ni inventar dos
 * envelopes que habria que mantener en paralelo.
 *
 * @param <T>           tipo del payload
 * @param type          nombre del evento o comando, p.ej. OrderCreated / email.send
 * @param eventId       identificador unico e inmutable de ESTE mensaje
 * @param occurredAt    momento en que ocurrio el hecho de negocio
 * @param traceId       id de la traza distribuida
 * @param correlationId id de la accion de negocio que origino la cadena
 * @param actor         usuario que provoco el evento (el "quien" de la auditoria)
 * @param aggregateId   entidad afectada, p.ej. el id del pedido
 * @param payload       datos propios del evento
 */
public record EventEnvelope<T>(

        @NotBlank(message = "type es obligatorio")
        String type,

        @NotBlank(message = "eventId es obligatorio")
        String eventId,

        @NotNull(message = "occurredAt es obligatorio")
        Instant occurredAt,

        String traceId,
        String correlationId,
        String actor,

        @NotBlank(message = "aggregateId es obligatorio")
        String aggregateId,

        // @Valid propaga la validacion al payload. Sin esto, las anotaciones de
        // OrderEventPayload no se evaluarian: Bean Validation no entra en los
        // objetos anidados a menos que se le indique explicitamente.
        @Valid
        @NotNull(message = "payload es obligatorio")
        T payload) {

    public static <T> EventEnvelope<T> of(String type, String aggregateId, String actor, T payload) {
        String id = UUID.randomUUID().toString();
        return new EventEnvelope<>(type, id, Instant.now(), id, aggregateId, actor, aggregateId, payload);
    }

    /** Atajo para los comandos de RabbitMQ, cuyo payload es un mapa por flujo. */
    public static EventEnvelope<Map<String, Object>> command(
            String type, String aggregateId, String actor, Map<String, Object> payload) {
        return of(type, aggregateId, actor, payload);
    }

    public EventEnvelope<T> withCorrelation(String correlationId, String traceId) {
        return new EventEnvelope<>(type, eventId, occurredAt, traceId, correlationId, actor, aggregateId, payload);
    }
}
