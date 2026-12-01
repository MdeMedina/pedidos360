package cl.duoc.pedidos360.kafkaadmin.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;

import cl.duoc.pedidos360.common.events.Messaging;
import cl.duoc.pedidos360.common.web.BusinessException;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.ActualizarConfiguracionRequest;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.AmpliarParticionesRequest;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.BrokerResponse;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.ClusterResponse;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.CrearTopicoRequest;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.GrupoConsumoResponse;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.LagParticionResponse;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.ParticionResponse;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.TopicoResponse;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.ConsumerGroupDescription;
import org.apache.kafka.clients.admin.ConsumerGroupListing;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.ListTopicsOptions;
import org.apache.kafka.clients.admin.MemberDescription;
import org.apache.kafka.clients.admin.NewPartitions;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.GroupNotEmptyException;
import org.apache.kafka.common.errors.InvalidPartitionsException;
import org.apache.kafka.common.errors.InvalidReplicationFactorException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Operaciones de administracion sobre el cluster de Kafka.
 *
 * Todo pasa por AdminClient, el mismo protocolo que usa la CLI kafka-topics. No
 * hay shell ni HTTP de por medio, asi que lo que se ve aqui es exactamente lo
 * que veria un administrador conectado por consola.
 *
 * TOPOLOGIA PROTEGIDA. Los topicos del Caso 0 y sus Dead Letter Topics no se
 * pueden borrar ni reconfigurar a ciegas desde esta API. Un administrador capaz
 * de destruir el sistema que administra no es una herramienta, es un accidente
 * esperando: borrar orders.events deja sin datos a reporteria y a auditoria de
 * golpe, y en Kafka eso no se deshace.
 */
@Service
public class KafkaAdminService {

    private static final Logger log = LoggerFactory.getLogger(KafkaAdminService.class);

    /** Topicos del Caso 0 y sus DLT: se listan e inspeccionan, pero no se borran. */
    private static final Set<String> TOPICOS_PROTEGIDOS = Set.of(
            Messaging.TOPIC_ORDERS_EVENTS,
            Messaging.TOPIC_AUDIT_TIMELINE,
            Messaging.deadLetterTopic(Messaging.TOPIC_ORDERS_EVENTS),
            Messaging.deadLetterTopic(Messaging.TOPIC_AUDIT_TIMELINE));

    /** Grupos de los microservicios: borrarlos reinicia su lectura del flujo. */
    private static final Set<String> GRUPOS_PROTEGIDOS = Set.of(
            Messaging.GROUP_REPORT,
            Messaging.GROUP_AUDIT);

    private final AdminClient admin;

    public KafkaAdminService(AdminClient admin) {
        this.admin = admin;
    }

    // ------------------------------------------------------------- cluster

    /** Brokers, controlador y totales. Es la vista de "salud" del cluster. */
    public ClusterResponse estadoCluster() {
        return ejecutar("cluster", "describe", () -> {
            var descripcion = admin.describeCluster();
            Node controlador = descripcion.controller().get();
            Collection<Node> nodos = descripcion.nodes().get();

            List<BrokerResponse> brokers = nodos.stream()
                    .sorted(Comparator.comparingInt(Node::id))
                    .map(n -> new BrokerResponse(n.id(), n.host(), n.port(),
                            controlador != null && controlador.id() == n.id()))
                    .toList();

            return new ClusterResponse(
                    descripcion.clusterId().get(),
                    brokers.size(),
                    brokers,
                    nombresDeTopicos(false).size(),
                    admin.listConsumerGroups().all().get().size());
        });
    }

    // ------------------------------------------------------------- topicos

    /** Todos los topicos del cluster, con particiones, replicas y configuraciones. */
    public List<TopicoResponse> listarTopicos(boolean incluirInternos) {
        Set<String> nombres = nombresDeTopicos(incluirInternos);
        if (nombres.isEmpty()) {
            return List.of();
        }
        return nombres.stream()
                .sorted()
                .map(this::describirTopico)
                .toList();
    }

    public TopicoResponse consultarTopico(String nombre) {
        if (!nombresDeTopicos(true).contains(nombre)) {
            throw BusinessException.notFound("Topico", nombre);
        }
        return describirTopico(nombre);
    }

    /**
     * Crea un topico con sus particiones, su factor de replicacion y sus
     * configuraciones iniciales (retencion, cleanup policy, lo que venga).
     */
    public TopicoResponse crearTopico(CrearTopicoRequest request) {
        NewTopic topico = new NewTopic(
                request.nombre(),
                request.particiones(),
                request.replicacion().shortValue());
        if (!request.configuraciones().isEmpty()) {
            topico.configs(request.configuraciones());
        }

        ejecutar("topico", request.nombre(), () -> {
            admin.createTopics(List.of(topico)).all().get();
            return null;
        });

        log.info("Topico creado: {} ({} particiones, replicacion {}, configs {})",
                request.nombre(), request.particiones(), request.replicacion(), request.configuraciones());
        return describirTrasMutacion(request.nombre());
    }

    /**
     * Cambia configuraciones de un topico existente SIN recrearlo.
     *
     * Se usa incrementalAlterConfigs y no alterConfigs, que esta obsoleto
     * precisamente porque reemplaza el conjunto entero: con el, cambiar
     * retention.ms devolveria cleanup.policy a su valor por defecto en silencio.
     * El incremental toca solo las claves enviadas.
     */
    public TopicoResponse actualizarConfiguracion(String nombre, ActualizarConfiguracionRequest request) {
        if (request.configuraciones().isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Debe enviar al menos una configuracion");
        }
        if (!nombresDeTopicos(true).contains(nombre)) {
            throw BusinessException.notFound("Topico", nombre);
        }

        ConfigResource recurso = new ConfigResource(ConfigResource.Type.TOPIC, nombre);
        Collection<AlterConfigOp> cambios = request.configuraciones().entrySet().stream()
                .map(e -> new AlterConfigOp(new ConfigEntry(e.getKey(), e.getValue()), AlterConfigOp.OpType.SET))
                .collect(Collectors.toList());

        ejecutar("configuracion", nombre, () -> {
            admin.incrementalAlterConfigs(Map.of(recurso, cambios)).all().get();
            return null;
        });

        log.info("Configuracion actualizada en {}: {}", nombre, request.configuraciones());
        return describirTopico(nombre);
    }

    /**
     * Amplia el numero de particiones.
     *
     * Kafka solo deja AUMENTAR, nunca reducir, y no es una limitacion arbitraria:
     * la particion de un mensaje se decide con hash(key) % numParticiones, asi
     * que cambiar el divisor rompe la garantia de orden por clave para los
     * mensajes ya escritos. Aumentar la rompe solo hacia adelante; reducir
     * obligaria a mover datos ya persistidos.
     */
    public TopicoResponse ampliarParticiones(String nombre, AmpliarParticionesRequest request) {
        TopicoResponse actual = consultarTopico(nombre);
        if (request.particiones() <= actual.particiones()) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    "Kafka solo permite aumentar particiones. El topico %s ya tiene %d."
                            .formatted(nombre, actual.particiones()));
        }

        ejecutar("particiones", nombre, () -> {
            admin.createPartitions(Map.of(nombre, NewPartitions.increaseTo(request.particiones()))).all().get();
            return null;
        });

        log.info("Topico {} ampliado de {} a {} particiones",
                nombre, actual.particiones(), request.particiones());
        return describirTrasMutacion(nombre);
    }

    public void eliminarTopico(String nombre) {
        if (TOPICOS_PROTEGIDOS.contains(nombre)) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    "El topico %s es parte de la topologia del sistema y no se puede eliminar".formatted(nombre));
        }
        if (nombre.startsWith("__")) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    "Los topicos internos de Kafka no se pueden eliminar");
        }

        ejecutar("topico", nombre, () -> {
            admin.deleteTopics(List.of(nombre)).all().get();
            return null;
        });
        log.info("Topico eliminado: {}", nombre);
    }

    /**
     * Describe un topico recien creado o modificado, esperando a que la
     * metadata se propague.
     *
     * createTopics() y createPartitions() vuelven cuando el CONTROLADOR acepta
     * la orden, no cuando todos los brokers la conocen. Describir el topico en
     * el instante siguiente puede responder UnknownTopicOrPartition, y el
     * usuario veria un 404 despues de una creacion que si funciono.
     *
     * Son milisegundos en la practica; el margen es generoso para un cluster
     * con carga.
     */
    private TopicoResponse describirTrasMutacion(String nombre) {
        BusinessException ultimoFallo = null;
        for (int intento = 1; intento <= 10; intento++) {
            try {
                return describirTopico(nombre);
            } catch (BusinessException ex) {
                if (ex.getStatus() != HttpStatus.NOT_FOUND) {
                    throw ex;
                }
                ultimoFallo = ex;
                log.debug("Metadata de {} aun no propagada (intento {}/10)", nombre, intento);
                try {
                    Thread.sleep(300);
                } catch (InterruptedException interrumpido) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
        throw ultimoFallo;
    }

    // ------------------------------------------------------ grupos de consumo

    /**
     * Grupos de consumo con su CONSUMER LAG, que es la metrica de salud del
     * pipeline (guia 3.3.1): lag = ultimo offset producido - ultimo confirmado.
     *
     *   lag ~ 0           al dia, procesando en tiempo real
     *   lag creciendo     el productor va mas rapido que el consumidor
     *   lag alto y quieto el consumidor se cayo o esta atascado
     */
    public List<GrupoConsumoResponse> listarGruposConsumo() {
        Collection<ConsumerGroupListing> listados = ejecutar("grupos", "list",
                () -> admin.listConsumerGroups().all().get());

        return listados.stream()
                .map(ConsumerGroupListing::groupId)
                .sorted()
                .map(this::describirGrupo)
                .toList();
    }

    public GrupoConsumoResponse consultarGrupo(String grupo) {
        boolean existe = ejecutar("grupos", grupo, () -> admin.listConsumerGroups().all().get())
                .stream().anyMatch(g -> g.groupId().equals(grupo));
        if (!existe) {
            throw BusinessException.notFound("Grupo de consumo", grupo);
        }
        return describirGrupo(grupo);
    }

    /**
     * Elimina un grupo de consumo, con lo que se olvidan sus offsets.
     *
     * Kafka exige que el grupo este vacio: con consumidores conectados devuelve
     * GroupNotEmptyException. Es una proteccion del broker, no nuestra, y tiene
     * sentido — borrar offsets bajo los pies de un consumidor activo le haria
     * reprocesar el topico entero sin aviso.
     */
    public void eliminarGrupo(String grupo) {
        if (GRUPOS_PROTEGIDOS.contains(grupo)) {
            throw new BusinessException(HttpStatus.CONFLICT,
                    ("El grupo %s pertenece a un microservicio del sistema. Borrarlo haria que "
                            + "reprocese el topico completo desde el inicio.").formatted(grupo));
        }
        ejecutar("grupo", grupo, () -> {
            admin.deleteConsumerGroups(List.of(grupo)).all().get();
            return null;
        });
        log.info("Grupo de consumo eliminado: {}", grupo);
    }

    // ------------------------------------------------------------- internos

    private Set<String> nombresDeTopicos(boolean incluirInternos) {
        return ejecutar("topicos", "list",
                () -> admin.listTopics(new ListTopicsOptions().listInternal(incluirInternos)).names().get());
    }

    private TopicoResponse describirTopico(String nombre) {
        return ejecutar("topico", nombre, () -> {
            TopicDescription descripcion = admin.describeTopics(List.of(nombre))
                    .allTopicNames().get().get(nombre);
            if (descripcion == null) {
                throw BusinessException.notFound("Topico", nombre);
            }

            Map<String, String> configuraciones = configuracionesDe(nombre);
            List<ParticionResponse> particiones = particionesDe(nombre, descripcion);

            int replicacion = descripcion.partitions().isEmpty()
                    ? 0 : descripcion.partitions().get(0).replicas().size();

            return new TopicoResponse(
                    nombre,
                    descripcion.partitions().size(),
                    replicacion,
                    descripcion.isInternal(),
                    TOPICOS_PROTEGIDOS.contains(nombre),
                    particiones.stream().mapToLong(ParticionResponse::mensajes).sum(),
                    particiones,
                    configuraciones);
        });
    }

    /**
     * Solo las configuraciones explicitas del topico.
     *
     * describeConfigs devuelve tambien las heredadas del broker, que son decenas
     * y no aportan: lo que importa en una pantalla de administracion es que se
     * fijo a proposito en ESTE topico.
     */
    private Map<String, String> configuracionesDe(String nombre) {
        ConfigResource recurso = new ConfigResource(ConfigResource.Type.TOPIC, nombre);
        Config config = ejecutar("configuracion", nombre,
                () -> admin.describeConfigs(List.of(recurso)).all().get().get(recurso));

        Map<String, String> resultado = new LinkedHashMap<>();
        if (config == null) {
            return resultado;
        }
        config.entries().stream()
                .filter(e -> e.source() == ConfigEntry.ConfigSource.DYNAMIC_TOPIC_CONFIG)
                .sorted(Comparator.comparing(ConfigEntry::name))
                .forEach(e -> resultado.put(e.name(), e.value()));
        return resultado;
    }

    /** Offsets inicial y final de cada particion: la diferencia son los mensajes vivos. */
    private List<ParticionResponse> particionesDe(String nombre, TopicDescription descripcion) {
        Map<TopicPartition, OffsetSpec> primeros = new LinkedHashMap<>();
        Map<TopicPartition, OffsetSpec> ultimos = new LinkedHashMap<>();
        for (TopicPartitionInfo info : descripcion.partitions()) {
            TopicPartition tp = new TopicPartition(nombre, info.partition());
            primeros.put(tp, OffsetSpec.earliest());
            ultimos.put(tp, OffsetSpec.latest());
        }

        Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> inicio =
                ejecutar("offsets", nombre, () -> admin.listOffsets(primeros).all().get());
        Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> fin =
                ejecutar("offsets", nombre, () -> admin.listOffsets(ultimos).all().get());

        List<ParticionResponse> particiones = new ArrayList<>();
        for (TopicPartitionInfo info : descripcion.partitions()) {
            TopicPartition tp = new TopicPartition(nombre, info.partition());
            particiones.add(new ParticionResponse(
                    info.partition(),
                    info.leader() == null ? -1 : info.leader().id(),
                    info.replicas().stream().map(Node::id).toList(),
                    info.isr().stream().map(Node::id).toList(),
                    offsetDe(inicio, tp),
                    offsetDe(fin, tp)));
        }
        return particiones;
    }

    private static long offsetDe(Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> mapa,
                                 TopicPartition tp) {
        var info = mapa.get(tp);
        return info == null ? 0L : info.offset();
    }

    private GrupoConsumoResponse describirGrupo(String grupo) {
        return ejecutar("grupo", grupo, () -> {
            ConsumerGroupDescription descripcion =
                    admin.describeConsumerGroups(List.of(grupo)).all().get().get(grupo);

            Map<TopicPartition, OffsetAndMetadata> confirmados =
                    admin.listConsumerGroupOffsets(grupo).partitionsToOffsetAndMetadata().get();

            // Quien tiene asignada cada particion: sirve para ver el reparto real
            // del grupo, que es lo que demuestra el balanceo de carga.
            Map<TopicPartition, String> duenos = new LinkedHashMap<>();
            if (descripcion != null) {
                for (MemberDescription miembro : descripcion.members()) {
                    for (TopicPartition tp : miembro.assignment().topicPartitions()) {
                        duenos.put(tp, miembro.consumerId());
                    }
                }
            }

            Map<TopicPartition, OffsetSpec> finales = confirmados.keySet().stream()
                    .collect(Collectors.toMap(tp -> tp, tp -> OffsetSpec.latest(), (a, b) -> a, LinkedHashMap::new));
            Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> fin =
                    finales.isEmpty() ? Map.of() : admin.listOffsets(finales).all().get();

            List<LagParticionResponse> detalle = confirmados.entrySet().stream()
                    .sorted(Comparator
                            .comparing((Map.Entry<TopicPartition, OffsetAndMetadata> e) -> e.getKey().topic())
                            .thenComparingInt(e -> e.getKey().partition()))
                    .map(e -> {
                        TopicPartition tp = e.getKey();
                        long actual = e.getValue().offset();
                        long ultimo = offsetDe(fin, tp);
                        return new LagParticionResponse(
                                tp.topic(), tp.partition(), actual, ultimo,
                                Math.max(0, ultimo - actual),
                                duenos.getOrDefault(tp, "(sin asignar)"));
                    })
                    .toList();

            return new GrupoConsumoResponse(
                    grupo,
                    descripcion == null ? "DESCONOCIDO" : descripcion.state().toString(),
                    descripcion == null ? 0 : descripcion.members().size(),
                    detalle.stream().mapToLong(LagParticionResponse::lag).sum(),
                    detalle);
        });
    }

    /**
     * Traduce los fallos del AdminClient a codigos HTTP con sentido.
     *
     * AdminClient es asincrono: todo llega envuelto en ExecutionException y la
     * causa real esta dentro. Sin esta traduccion, crear un topico que ya existe
     * devolveria un 500 generico en vez de un 409 que el frontend puede explicar.
     */
    private <T> T ejecutar(String tipo, String objetivo, OperacionKafka<T> operacion) {
        try {
            return operacion.ejecutar();
        } catch (BusinessException ex) {
            throw ex;
        } catch (ExecutionException ex) {
            throw traducir(tipo, objetivo, ex.getCause() == null ? ex : ex.getCause());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Operacion interrumpida sobre %s %s".formatted(tipo, objetivo));
        } catch (Exception ex) {
            throw traducir(tipo, objetivo, ex);
        }
    }

    private BusinessException traducir(String tipo, String objetivo, Throwable causa) {
        log.warn("Fallo administrando {} '{}': {}", tipo, objetivo, causa.toString());

        if (causa instanceof TopicExistsException) {
            return new BusinessException(HttpStatus.CONFLICT, "El topico %s ya existe".formatted(objetivo));
        }
        if (causa instanceof UnknownTopicOrPartitionException) {
            return BusinessException.notFound("Topico o particion", objetivo);
        }
        if (causa instanceof InvalidReplicationFactorException) {
            return new BusinessException(HttpStatus.CONFLICT,
                    "El factor de replicacion supera el numero de brokers del cluster");
        }
        if (causa instanceof InvalidPartitionsException) {
            return new BusinessException(HttpStatus.CONFLICT,
                    "Numero de particiones invalido: Kafka solo permite aumentarlo");
        }
        if (causa instanceof GroupNotEmptyException) {
            return new BusinessException(HttpStatus.CONFLICT,
                    "El grupo %s tiene consumidores conectados. Detenlos antes de eliminarlo.".formatted(objetivo));
        }
        if (causa instanceof TimeoutException) {
            return new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                    "El cluster de Kafka no respondio a tiempo");
        }
        return new BusinessException(HttpStatus.BAD_GATEWAY,
                "Error administrando %s %s: %s".formatted(tipo, objetivo, causa.getMessage()));
    }

    @FunctionalInterface
    private interface OperacionKafka<T> {
        T ejecutar() throws Exception;
    }
}
