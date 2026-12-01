package cl.duoc.pedidos360.common.messaging;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import cl.duoc.pedidos360.common.events.EventEnvelope;
import cl.duoc.pedidos360.common.events.Messaging;
import cl.duoc.pedidos360.common.events.OrderEventPayload;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.annotation.KafkaListenerConfigurer;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpointRegistrar;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.kafka.listener.RecordInterceptor;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.messaging.handler.annotation.support.MethodArgumentNotValidException;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.validation.Validator;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

/**
 * Consumo de eventos de Kafka con las cuatro defensas de la guia 3.3.3:
 * validacion de payloads, reintentos con backoff, Dead Letter Topic y logging
 * contextual.
 *
 * ERROR HANDLING DESERIALIZER. Si un mensaje llega con JSON corrupto, la
 * deserializacion falla ANTES de entrar al listener. Sin envolver el
 * deserializador, el consumidor reintenta el mismo mensaje para siempre y
 * bloquea la particion completa: es la "poison pill" clasica. Envuelto, el fallo
 * se convierte en un registro con error que el error handler manda a la DLT.
 */
@Configuration
@EnableKafka
@ConditionalOnProperty(prefix = "pedidos360.messaging", name = "kafka-enabled", havingValue = "true")
public class KafkaConsumerConfig implements KafkaListenerConfigurer {

    private static final Logger log = LoggerFactory.getLogger(KafkaConsumerConfig.class);

    private final LocalValidatorFactoryBean validator;

    /**
     * Hilos por listener. Debe coincidir con el numero de particiones del topico:
     * la guia 3.3.1 lo llama "la regla de oro" — el paralelismo maximo de un
     * consumer group es igual al numero de particiones. Con menos hilos se
     * desaprovechan particiones; con mas, los sobrantes quedan ociosos.
     */
    @Value("${pedidos360.messaging.kafka-concurrency:3}")
    private int concurrencia;

    public KafkaConsumerConfig(LocalValidatorFactoryBean validator) {
        this.validator = validator;
    }

    /** Habilita @Valid en los parametros de los metodos @KafkaListener. */
    @Override
    public void configureKafkaListeners(KafkaListenerEndpointRegistrar registrar) {
        registrar.setValidator(this.validator);
    }

    @Bean
    Validator kafkaPayloadValidator() {
        return this.validator;
    }

    /**
     * Deserializador TIPADO a EventEnvelope&lt;OrderEventPayload&gt;.
     *
     * El tipo generico no puede ir en una propiedad de texto, asi que se
     * construye el JavaType a mano. Sin esto Jackson devolveria el payload como
     * LinkedHashMap y el record quedaria con los campos en null, que es
     * exactamente el agujero que el DTO viene a tapar.
     */
    @Bean
    ConsumerFactory<String, EventEnvelope<OrderEventPayload>> envelopeConsumerFactory(
            KafkaProperties kafkaProperties, ObjectMapper objectMapper) {

        Map<String, Object> props = new HashMap<>(kafkaProperties.buildConsumerProperties(null));
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        // Leer de a 100 registros por poll en vez de 500: lotes mas cortos
        // significan commits mas frecuentes y menos trabajo repetido si el
        // consumidor muere a medio lote.
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 100);

        JavaType tipo = objectMapper.getTypeFactory()
                .constructParametricType(EventEnvelope.class, OrderEventPayload.class);

        JsonDeserializer<EventEnvelope<OrderEventPayload>> delegado =
                new JsonDeserializer<>(tipo, objectMapper, false);
        delegado.addTrustedPackages("cl.duoc.pedidos360.*");

        return new DefaultKafkaConsumerFactory<>(
                props,
                new StringDeserializer(),
                new ErrorHandlingDeserializer<>(delegado));
    }

    @Bean
    ConcurrentKafkaListenerContainerFactory<String, EventEnvelope<OrderEventPayload>> envelopeListenerFactory(
            ConsumerFactory<String, EventEnvelope<OrderEventPayload>> envelopeConsumerFactory,
            KafkaTemplate<String, Object> kafkaTemplate) {

        ConcurrentKafkaListenerContainerFactory<String, EventEnvelope<OrderEventPayload>> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(envelopeConsumerFactory);
        factory.setConcurrency(concurrencia);
        factory.setCommonErrorHandler(errorHandler(kafkaTemplate));
        factory.setRecordInterceptor(mdcInterceptor());

        log.info("Listener Kafka: concurrencia={} reintentos=3 con backoff exponencial, luego {}",
                concurrencia, Messaging.DLT_SUFFIX);
        return factory;
    }

    /**
     * Reintentos y Dead Letter Topic.
     *
     * Backoff EXPONENCIAL (1s, 2s, 4s) y no fijo: si el fallo viene de una base
     * de datos saturada, reintentar siempre al mismo ritmo la mantiene saturada.
     * Es la "tormenta de reintentos" de la guia 3.3.3.
     *
     * Agotados los intentos, el mensaje va a "&lt;topico&gt;.DLT" con cabeceras que
     * Spring agrega solo: topico original, particion, offset, excepcion y
     * stacktrace. Nada se pierde en silencio.
     */
    private DefaultErrorHandler errorHandler(KafkaTemplate<String, Object> kafkaTemplate) {
        // El nombre del Dead Letter Topic se fija EXPLICITAMENTE.
        //
        // Por defecto Spring Kafka usa el sufijo "-dlt" en minusculas, asi que
        // publicaria en "orders.events-dlt" mientras KafkaTopicsConfig declara
        // "orders.events.DLT". El resultado es peor que un nombre feo: los
        // topicos declarados —con 30 dias de retencion, pensados para poder
        // investigar un incidente— quedan vacios, y los que se usan de verdad
        // se autocrean con los 7 dias del broker. Los mensajes fallidos se
        // borrarian tres semanas antes de lo previsto.
        //
        // ".DLT" ademas es el sufijo que describe la guia 3.3.3.
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (registro, excepcion) -> new TopicPartition(
                        Messaging.deadLetterTopic(registro.topic()),
                        // Misma particion que el original: conserva la
                        // correspondencia al investigar. Si el DLT tuviera
                        // menos particiones, Spring lo detecta y reparte.
                        registro.partition()));

        ExponentialBackOffWithMaxRetries backoff = new ExponentialBackOffWithMaxRetries(3);
        backoff.setInitialInterval(1000L);
        backoff.setMultiplier(2.0);
        backoff.setMaxInterval(10000L);

        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backoff);

        // Un payload invalido o ilegible NO mejora reintentandolo: el mensaje es
        // el mismo las tres veces. Va directo a la DLT y el consumidor sigue con
        // el siguiente, que es el punto de tener DLT (evitar el bloqueo de cabeza
        // de linea).
        handler.addNotRetryableExceptions(
                MethodArgumentNotValidException.class,
                org.springframework.kafka.support.serializer.DeserializationException.class,
                IllegalArgumentException.class);

        handler.setLogLevel(org.springframework.kafka.KafkaException.Level.WARN);

        // Niveles de log de la guia 3.3.3: WARN mientras se reintenta, ERROR
        // cuando el mensaje se da por perdido y va a la DLT. Sin esto, la
        // publicacion en la DLT solo se registra a nivel DEBUG y un fallo
        // definitivo pasa desapercibido en produccion.
        handler.setRetryListeners(new RetryListener() {

            @Override
            public void failedDelivery(ConsumerRecord<?, ?> registro, Exception ex, int intento) {
                log.warn("Intento {} fallido en {}-{}@{}: {}",
                        intento, registro.topic(), registro.partition(), registro.offset(),
                        causaRaiz(ex));
            }

            @Override
            public void recovered(ConsumerRecord<?, ?> registro, Exception ex) {
                log.error("Fallo definitivo en {}-{}@{}, enviado a {}: {}",
                        registro.topic(), registro.partition(), registro.offset(),
                        Messaging.deadLetterTopic(registro.topic()), causaRaiz(ex));
            }

            @Override
            public void recoveryFailed(ConsumerRecord<?, ?> registro, Exception original, Exception fallo) {
                // El peor caso: ni siquiera se pudo guardar el mensaje fallido.
                // Kafka no confirmara el offset, asi que se reintentara.
                log.error("No se pudo publicar en la DLT {}-{}@{}: {}",
                        registro.topic(), registro.partition(), registro.offset(), fallo.getMessage());
            }
        });
        return handler;
    }

    /**
     * Logging contextual (guia 3.3.3, MDC).
     *
     * En un sistema asincrono el stacktrace no sirve para rastrear: el hilo que
     * procesa no es el que publico. Poniendo el traceId en el MDC antes de
     * procesar, TODAS las lineas de log del consumidor lo llevan sin que haya que
     * pasarlo por parametro, y se puede cruzar con los logs de orders.
     */
    private RecordInterceptor<String, EventEnvelope<OrderEventPayload>> mdcInterceptor() {
        return new RecordInterceptor<>() {
            @Override
            public ConsumerRecord<String, EventEnvelope<OrderEventPayload>> intercept(
                    ConsumerRecord<String, EventEnvelope<OrderEventPayload>> record,
                    org.apache.kafka.clients.consumer.Consumer<String, EventEnvelope<OrderEventPayload>> consumer) {

                // Se leen de las CABECERAS, no del cuerpo: siguen disponibles
                // aunque el payload no se haya podido deserializar.
                ponerEnMdc("traceId", cabecera(record, Messaging.HEADER_TRACE_ID));
                ponerEnMdc("eventId", cabecera(record, Messaging.HEADER_EVENT_ID));
                ponerEnMdc("eventType", cabecera(record, Messaging.HEADER_EVENT_TYPE));
                ponerEnMdc("topic", record.topic());
                ponerEnMdc("partition", String.valueOf(record.partition()));
                ponerEnMdc("offset", String.valueOf(record.offset()));
                return record;
            }

            @Override
            public void afterRecord(
                    ConsumerRecord<String, EventEnvelope<OrderEventPayload>> record,
                    org.apache.kafka.clients.consumer.Consumer<String, EventEnvelope<OrderEventPayload>> consumer) {
                // Imprescindible: los hilos del consumidor se reutilizan, y un MDC
                // sin limpiar hace que el proximo mensaje salga con el traceId del
                // anterior. Un log que miente es peor que no tener log.
                MDC.clear();
            }
        };
    }

    /**
     * Mensaje util de una excepcion envuelta.
     *
     * Spring envuelve el fallo del listener en ListenerExecutionFailedException,
     * cuyo mensaje es siempre el mismo: "Listener method could not be invoked
     * with the incoming message". Eso no le sirve a nadie para diagnosticar. La
     * causa raiz es la que dice QUE paso: que campo no valido, o por que no se
     * pudo deserializar.
     */
    private static String causaRaiz(Throwable ex) {
        Throwable actual = ex;
        while (actual.getCause() != null && actual.getCause() != actual) {
            if (actual instanceof MethodArgumentNotValidException invalida) {
                return "validacion: " + camposInvalidos(invalida);
            }
            actual = actual.getCause();
        }
        if (actual instanceof MethodArgumentNotValidException invalida) {
            return "validacion: " + camposInvalidos(invalida);
        }
        String detalle = actual.getMessage();
        return "%s: %s".formatted(actual.getClass().getSimpleName(),
                detalle == null ? "sin detalle" : detalle.replaceAll("\\s+", " "));
    }

    /**
     * Solo el campo y el motivo, no el volcado entero.
     *
     * El toString() de MethodArgumentNotValidException incluye todos los codigos
     * de resolucion de mensajes de Spring: media pantalla por cada campo. Lo que
     * hace falta para diagnosticar cabe en una linea.
     */
    private static String camposInvalidos(MethodArgumentNotValidException ex) {
        return ex.getBindingResult().getFieldErrors().stream()
                .map(error -> "%s (%s)".formatted(error.getField(), error.getDefaultMessage()))
                .collect(java.util.stream.Collectors.joining(", "));
    }

    private static void ponerEnMdc(String clave, String valor) {
        if (valor != null) {
            MDC.put(clave, valor);
        }
    }

    private static String cabecera(ConsumerRecord<?, ?> record, String nombre) {
        Header header = record.headers().lastHeader(nombre);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
