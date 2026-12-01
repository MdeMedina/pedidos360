package cl.duoc.pedidos360.kafkaadmin.api;

import java.util.List;
import java.util.Map;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/**
 * Contratos de entrada y salida del administrador de Kafka.
 *
 * Todo lo que entra se valida en el borde. Un nombre de topico con un espacio o
 * un factor de replicacion de 0 no llegan al cluster: se rechazan con 400 y un
 * mensaje que dice que corregir, en vez de propagar un error oscuro del broker.
 */
public final class KafkaAdminDtos {

    private KafkaAdminDtos() {
    }

    /**
     * Kafka acepta letras, numeros, punto, guion bajo y guion. Cualquier otra
     * cosa la rechaza el broker, asi que se valida antes de gastar el viaje.
     */
    private static final String NOMBRE_VALIDO = "^[a-zA-Z0-9._-]+$";

    private static final String MENSAJE_NOMBRE =
            "Solo se permiten letras, numeros, punto, guion bajo y guion";

    // ------------------------------------------------------------- entradas

    @Schema(description = "Alta de un topico nuevo")
    public record CrearTopicoRequest(

            @NotBlank(message = "El nombre del topico es obligatorio")
            @Pattern(regexp = NOMBRE_VALIDO, message = MENSAJE_NOMBRE)
            @Schema(example = "demo.pedidos")
            String nombre,

            // El limite superior no es de Kafka sino de sentido comun: mas
            // particiones que consumidores posibles solo agrega sobrecarga de
            // metadatos sin ganar paralelismo.
            @NotNull(message = "El numero de particiones es obligatorio")
            @Min(value = 1, message = "Debe haber al menos una particion")
            @Max(value = 50, message = "Maximo 50 particiones para este laboratorio")
            @Schema(example = "3")
            Integer particiones,

            @NotNull(message = "El factor de replicacion es obligatorio")
            @Min(value = 1, message = "El factor de replicacion minimo es 1")
            @Max(value = 5, message = "Maximo 5 replicas")
            @Schema(example = "1", description = "No puede superar el numero de brokers del cluster")
            Integer replicacion,

            @Schema(description = "Configuraciones del topico, p.ej. retention.ms o cleanup.policy")
            Map<String, String> configuraciones) {

        public CrearTopicoRequest {
            configuraciones = configuraciones == null ? Map.of() : Map.copyOf(configuraciones);
        }
    }

    @Schema(description = "Cambio de configuraciones de un topico existente")
    public record ActualizarConfiguracionRequest(

            @NotNull(message = "Debe indicar al menos una configuracion")
            @Schema(example = "{\"retention.ms\":\"604800000\",\"cleanup.policy\":\"delete\"}")
            Map<String, String> configuraciones) {
    }

    @Schema(description = "Ampliacion del numero de particiones")
    public record AmpliarParticionesRequest(

            @NotNull(message = "El numero de particiones es obligatorio")
            @Min(value = 1, message = "Debe haber al menos una particion")
            @Max(value = 50, message = "Maximo 50 particiones para este laboratorio")
            @Schema(example = "6")
            Integer particiones) {
    }

    // ------------------------------------------------------------- salidas

    @Schema(description = "Detalle de un topico")
    public record TopicoResponse(
            String nombre,
            int particiones,
            int replicacion,
            boolean interno,
            boolean protegido,
            long mensajesAproximados,
            List<ParticionResponse> detalleParticiones,
            Map<String, String> configuraciones) {
    }

    @Schema(description = "Una particion y sus replicas")
    public record ParticionResponse(
            int particion,
            int lider,
            List<Integer> replicas,
            List<Integer> enSincronia,
            long offsetInicial,
            long offsetFinal) {

        /** Mensajes retenidos ahora mismo: lo borrado por retencion ya no cuenta. */
        public long mensajes() {
            return offsetFinal - offsetInicial;
        }
    }

    @Schema(description = "Grupo de consumo y su retraso respecto del productor")
    public record GrupoConsumoResponse(
            String grupo,
            String estado,
            int miembros,
            long lagTotal,
            List<LagParticionResponse> detalle) {
    }

    @Schema(description = "Consumer lag de una particion concreta")
    public record LagParticionResponse(
            String topico,
            int particion,
            long offsetActual,
            long offsetFinal,
            long lag,
            String miembro) {
    }

    @Schema(description = "Estado general del cluster")
    public record ClusterResponse(
            String clusterId,
            int brokers,
            List<BrokerResponse> detalleBrokers,
            int topicos,
            int gruposConsumo) {
    }

    @Schema(description = "Un broker del cluster")
    public record BrokerResponse(int id, String host, int puerto, boolean controlador) {
    }

    @Schema(description = "Resultado de una operacion de administracion")
    public record OperacionResponse(String operacion, String objetivo, String detalle) {
    }
}
