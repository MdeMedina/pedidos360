package cl.duoc.pedidos360.audit.consumer;

import cl.duoc.pedidos360.audit.service.AuditRecorder;
import cl.duoc.pedidos360.common.events.EventEnvelope;
import cl.duoc.pedidos360.common.events.Messaging;
import cl.duoc.pedidos360.common.events.OrderEventPayload;

import jakarta.validation.Valid;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

/**
 * Linea de tiempo de auditoria sobre audit.timeline.
 *
 * Es el SEGUNDO grupo de consumo del mismo flujo de eventos. Reporteria y
 * auditoria leen lo mismo sin quitarselo la una a la otra, cada una con su
 * offset: si auditoria se cae una hora, al volver se pone al dia sola sin que
 * reporteria se entere.
 */
@Component
@ConditionalOnProperty(prefix = "pedidos360.messaging", name = "kafka-enabled", havingValue = "true")
public class AuditTimelineListener {

    private static final Logger log = LoggerFactory.getLogger(AuditTimelineListener.class);

    private final AuditRecorder recorder;

    public AuditTimelineListener(AuditRecorder recorder) {
        this.recorder = recorder;
    }

    @KafkaListener(
            topics = Messaging.TOPIC_AUDIT_TIMELINE,
            groupId = "${spring.kafka.consumer.group-id:" + Messaging.GROUP_AUDIT + "}",
            containerFactory = "envelopeListenerFactory")
    public void onAuditEvent(@Valid EventEnvelope<OrderEventPayload> envelope,
                             @Header(KafkaHeaders.RECEIVED_PARTITION) int particion,
                             @Header(KafkaHeaders.OFFSET) long offset) {

        log.debug("[audit] {} pedido={} particion={} offset={}",
                envelope.type(), envelope.aggregateId(), particion, offset);

        recorder.record(envelope);
    }
}
