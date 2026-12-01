package cl.duoc.pedidos360.common.messaging;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import cl.duoc.pedidos360.common.events.Messaging;

import org.apache.kafka.common.config.TopicConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * Topicos del Caso 0, declarados en codigo para que la topologia nazca con la
 * aplicacion y no dependa de que alguien recuerde crearla a mano.
 *
 * CADA FLUJO TIENE SUS PROPIOS PARAMETROS, y no es decoracion: la politica de
 * retencion expresa para que sirve el topico.
 *
 *   orders.events     delete, 7 dias
 *       Flujo de trabajo. Reporteria lo relee para reconstruir KPIs, pero a los
 *       siete dias ya nadie necesita el detalle y conservarlo solo cuesta disco.
 *
 *   audit.timeline    compact + delete, 30 dias
 *       Auditoria. La compactacion conserva el ULTIMO evento de cada pedido
 *       indefinidamente: aunque pasen los 30 dias, el estado final de cada
 *       pedido sigue ahi. Es la diferencia entre guardar el historial completo
 *       y guardar la foto final, y para auditar basta la foto.
 *
 *   *.DLT             delete, 30 dias
 *       Mensajes que fallaron. Se declaran explicitamente en vez de dejar que
 *       Kafka los autocree, porque si heredaran los 7 dias del flujo principal
 *       se borrarian justo cuando alguien va a investigar el incidente.
 */
@Configuration
@ConditionalOnClass(KafkaTemplate.class)
@ConditionalOnProperty(prefix = "pedidos360.messaging", name = "kafka-enabled", havingValue = "true")
public class KafkaTopicsConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaTopicsConfig.class);

    /**
     * Particiones = paralelismo maximo del grupo de consumo (guia 3.3.1).
     * Tres es lo que da trabajo a los tres hilos de cada listener.
     */
    @Value("${pedidos360.messaging.kafka-partitions:3}")
    private int particiones;

    /**
     * Copias de cada particion. Por defecto 3, que es el cluster de
     * infra/kafka/compose.yml. Con un solo broker hay que bajarlo a 1 desde el
     * .env: Kafka no puede replicar mas veces que brokers tiene y rechaza la
     * creacion del topico con InvalidReplicationFactorException.
     */
    @Value("${pedidos360.messaging.kafka-replication-factor:3}")
    private int replicacion;

    @Bean
    org.apache.kafka.clients.admin.NewTopic ordersEventsTopic() {
        return TopicBuilder.name(Messaging.TOPIC_ORDERS_EVENTS)
                .partitions(particiones)
                .replicas(replicacion)
                .configs(configuraciones(
                        TopicConfig.CLEANUP_POLICY_DELETE,
                        Duration.ofDays(7)))
                .build();
    }

    @Bean
    org.apache.kafka.clients.admin.NewTopic auditTimelineTopic() {
        return TopicBuilder.name(Messaging.TOPIC_AUDIT_TIMELINE)
                .partitions(particiones)
                .replicas(replicacion)
                .configs(configuraciones(
                        TopicConfig.CLEANUP_POLICY_COMPACT + "," + TopicConfig.CLEANUP_POLICY_DELETE,
                        Duration.ofDays(30)))
                .build();
    }

    @Bean
    org.apache.kafka.clients.admin.NewTopic ordersEventsDeadLetterTopic() {
        return deadLetter(Messaging.TOPIC_ORDERS_EVENTS);
    }

    @Bean
    org.apache.kafka.clients.admin.NewTopic auditTimelineDeadLetterTopic() {
        return deadLetter(Messaging.TOPIC_AUDIT_TIMELINE);
    }

    private org.apache.kafka.clients.admin.NewTopic deadLetter(String topicoOrigen) {
        String nombre = Messaging.deadLetterTopic(topicoOrigen);
        log.debug("Declarando Dead Letter Topic {}", nombre);
        return TopicBuilder.name(nombre)
                .partitions(particiones)
                .replicas(replicacion)
                .configs(configuraciones(TopicConfig.CLEANUP_POLICY_DELETE, Duration.ofDays(30)))
                .build();
    }

    private Map<String, String> configuraciones(String politicaLimpieza, Duration retencion) {
        Map<String, String> configs = new LinkedHashMap<>();
        configs.put(TopicConfig.CLEANUP_POLICY_CONFIG, politicaLimpieza);
        configs.put(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(retencion.toMillis()));

        // Techo de disco por particion, ademas del limite por tiempo. Se aplica
        // el que se cumpla primero: sin el, una rafaga inesperada puede llenar
        // el disco mucho antes de que venza la retencion por tiempo.
        configs.put(TopicConfig.RETENTION_BYTES_CONFIG, String.valueOf(512L * 1024 * 1024));

        // min.insync.replicas=2 junto a acks=all en el productor: una escritura
        // se confirma solo cuando la tienen al menos dos brokers. Es lo que
        // convierte "replicado" en "no se pierde". Con un solo broker no aplica.
        if (replicacion >= 2) {
            configs.put(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG, "2");
        }
        return configs;
    }
}
