package cl.duoc.pedidos360.kafkaadmin.config;

import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Cliente de administracion de Kafka.
 *
 * Es una pieza distinta de KafkaTemplate: el template publica mensajes, el
 * AdminClient manipula METADATOS del cluster —topicos, particiones,
 * configuraciones y grupos de consumo— por el mismo protocolo nativo que usa la
 * CLI kafka-topics. No hay ninguna llamada HTTP ni ningun shell de por medio.
 *
 * Los timeouts son cortos a proposito. Si el cluster no responde, es preferible
 * devolver 503 en pocos segundos a dejar colgada la peticion del navegador: el
 * administrador es una herramienta interactiva, no un proceso batch.
 */
@Configuration
public class KafkaAdminClientConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaAdminClientConfig.class);

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    @Bean(destroyMethod = "close")
    public AdminClient adminClient() {
        Map<String, Object> props = new HashMap<>();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 10000);
        props.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 15000);
        props.put(AdminClientConfig.RETRIES_CONFIG, 2);
        props.put(AdminClientConfig.CLIENT_ID_CONFIG, "pedidos360-kafkaadmin");

        log.info("AdminClient de Kafka apuntando a {}", bootstrapServers);
        return AdminClient.create(props);
    }
}
