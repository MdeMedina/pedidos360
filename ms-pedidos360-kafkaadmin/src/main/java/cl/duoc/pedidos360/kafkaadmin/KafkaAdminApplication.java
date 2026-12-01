package cl.duoc.pedidos360.kafkaadmin;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Microservicio administrador de Kafka (EP5).
 *
 * Hermano del administrador de RabbitMQ, con la misma idea: exponer las
 * operaciones de la plataforma de mensajeria como una API REST protegida por rol
 * Admin, en vez de depender de que alguien entre por SSH a correr kafka-topics.
 *
 * El escaneo incluye el paquete comun para heredar seguridad (validacion del JWT
 * de Entra ID), CORS y el manejo uniforme de errores.
 */
@SpringBootApplication(scanBasePackages = {
        "cl.duoc.pedidos360.kafkaadmin",
        "cl.duoc.pedidos360.common"
})
public class KafkaAdminApplication {

    public static void main(String[] args) {
        SpringApplication.run(KafkaAdminApplication.class, args);
    }
}
