package cl.duoc.pedidos360.report.consumer;

import cl.duoc.pedidos360.common.events.EventEnvelope;
import cl.duoc.pedidos360.common.events.Messaging;
import cl.duoc.pedidos360.common.events.OrderEventPayload;
import cl.duoc.pedidos360.report.service.ReportProjector;

import jakarta.validation.Valid;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

/**
 * Proyeccion de lectura de reporteria sobre orders.events.
 *
 * Grupo de consumo propio: auditoria lee los MISMOS eventos con su propio grupo
 * y su propio offset. Esa es la ventaja de Kafka sobre una cola — el evento no
 * se consume, se lee, y cada consumidor avanza a su ritmo.
 *
 * La clase es deliberadamente delgada: recibe, registra y delega. Toda la logica
 * de negocio vive en ReportProjector, que no sabe que existe Kafka y por eso se
 * puede probar con un simple new.
 */
@Component
@ConditionalOnProperty(prefix = "pedidos360.messaging", name = "kafka-enabled", havingValue = "true")
public class OrdersEventsListener {

    private static final Logger log = LoggerFactory.getLogger(OrdersEventsListener.class);

    private final ReportProjector projector;

    public OrdersEventsListener(ReportProjector projector) {
        this.projector = projector;
    }

    /**
     * @Valid dispara Bean Validation sobre el envelope y, por el @Valid interno,
     * sobre el payload. Un evento sin orderId o con total negativo no llega
     * nunca al proyector: se va al Dead Letter Topic sin reintentos, porque
     * reintentar un dato invalido da el mismo dato invalido.
     */
    @KafkaListener(
            topics = Messaging.TOPIC_ORDERS_EVENTS,
            groupId = "${spring.kafka.consumer.group-id:" + Messaging.GROUP_REPORT + "}",
            containerFactory = "envelopeListenerFactory")
    public void onOrderEvent(@Valid EventEnvelope<OrderEventPayload> envelope,
                             @Header(KafkaHeaders.RECEIVED_PARTITION) int particion,
                             @Header(KafkaHeaders.OFFSET) long offset) {

        // traceId, eventId y topic ya estan en el MDC (ver KafkaConsumerConfig),
        // asi que no hace falta repetirlos en cada linea.
        log.debug("[report] {} pedido={} particion={} offset={}",
                envelope.type(), envelope.aggregateId(), particion, offset);

        projector.apply(envelope.type(), envelope.occurredAt(), envelope.payload());
    }
}
