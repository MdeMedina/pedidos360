package cl.duoc.pedidos360.common.messaging;

import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.serializer.JsonSerializer;

/**
 * Tuning del productor (guia 3.3.2, "Tuning (buffers, retention) y pruebas de carga").
 *
 * Por defecto Kafka envia mensaje por mensaje: baja latencia pero bajo
 * throughput, porque cada envio es un viaje de red. Las tres propiedades de
 * abajo cambian esa economia agrupando mensajes antes de salir.
 *
 * La base se toma de KafkaProperties, es decir del application.yml, y el tuning
 * se superpone encima. Si en cambio se construyera el mapa desde cero, como hace
 * el ejemplo de la guia, se perderian acks=all y enable.idempotence, que son
 * justamente las que evitan perder o duplicar eventos de negocio.
 */
@Configuration
@ConditionalOnProperty(prefix = "pedidos360.messaging", name = "kafka-enabled", havingValue = "true")
public class KafkaProducerConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaProducerConfig.class);

    /** 32 KB por lote: el doble del valor por defecto. */
    private static final int BATCH_SIZE = 32 * 1024;

    /**
     * 20 ms de espera para llenar el lote.
     *
     * Es el unico parametro que cuesta latencia, y es un intercambio consciente:
     * un evento de pedido que llega 20 ms mas tarde a reporteria no le importa a
     * nadie, mientras que agrupar reduce mucho el numero de viajes de red bajo
     * carga. Si hubiera un consumidor en linea critica, este valor seria 0.
     */
    private static final int LINGER_MS = 20;

    /**
     * Buffer total del productor: 64 MB.
     *
     * Si Kafka se cae, el productor acumula aqui en vez de fallar al instante.
     * Cuando el buffer se llena, send() bloquea segun max.block.ms, que se deja
     * corto a proposito: es preferible que falle la peticion HTTP y el usuario lo
     * sepa, a que el hilo se quede colgado un minuto.
     */
    private static final long BUFFER_MEMORY = 64L * 1024 * 1024;

    @Bean
    ProducerFactory<String, Object> eventProducerFactory(KafkaProperties kafkaProperties) {
        Map<String, Object> props = new HashMap<>(kafkaProperties.buildProducerProperties(null));

        // --- Durabilidad: NO son opcionales, y por eso viven aqui ---
        //
        // Estaban solo en el application.yml de orders, asi que reporteria y
        // auditoria publicaban en el Dead Letter Topic con acks=1. El DLT es
        // justamente donde peor sienta perder un mensaje: es la evidencia de un
        // fallo que alguien va a investigar.
        //
        // acks=all + min.insync.replicas=2 (ver KafkaTopicsConfig): una
        // escritura se confirma solo cuando la tienen al menos dos brokers.
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        // Idempotencia del PRODUCTOR: el broker descarta duplicados por numero
        // de secuencia si un reintento de red reenvia el mismo lote. Ojo, esto
        // protege el tramo productor->broker; la idempotencia del CONSUMIDOR es
        // otra cosa y se resuelve con el eventId (guia 3.3.3).
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        // Con idempotencia activa, Kafka admite hasta 5 lotes en vuelo sin
        // perder el orden dentro de la particion.
        props.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5);
        // JSON puro, sin la cabecera __TypeId__ de Jackson: el mensaje debe
        // poder leerlo un consumidor escrito en otro lenguaje.
        props.put(JsonSerializer.ADD_TYPE_INFO_HEADERS, false);

        props.put(ProducerConfig.BATCH_SIZE_CONFIG, BATCH_SIZE);
        props.put(ProducerConfig.LINGER_MS_CONFIG, LINGER_MS);
        // snappy: el mejor equilibrio entre CPU y red para payloads JSON, que
        // comprimen muy bien por repetir nombres de campo en cada mensaje.
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "snappy");
        props.put(ProducerConfig.BUFFER_MEMORY_CONFIG, BUFFER_MEMORY);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 5000);

        // Reintentos del propio cliente ante errores transitorios del broker.
        // Son seguros sin reordenar mensajes porque enable.idempotence esta
        // activo unas lineas mas arriba.
        props.put(ProducerConfig.RETRIES_CONFIG, 3);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30000);
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 10000);

        log.info("Productor Kafka: batch={}KB linger={}ms compression=snappy buffer={}MB",
                BATCH_SIZE / 1024, LINGER_MS, BUFFER_MEMORY / (1024 * 1024));
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    KafkaTemplate<String, Object> kafkaTemplate(ProducerFactory<String, Object> eventProducerFactory) {
        return new KafkaTemplate<>(eventProducerFactory);
    }
}
