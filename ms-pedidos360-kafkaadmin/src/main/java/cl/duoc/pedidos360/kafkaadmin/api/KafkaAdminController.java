package cl.duoc.pedidos360.kafkaadmin.api;

import java.util.List;

import cl.duoc.pedidos360.common.security.Roles;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.ActualizarConfiguracionRequest;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.AmpliarParticionesRequest;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.ClusterResponse;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.CrearTopicoRequest;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.GrupoConsumoResponse;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.OperacionResponse;
import cl.duoc.pedidos360.kafkaadmin.api.KafkaAdminDtos.TopicoResponse;
import cl.duoc.pedidos360.kafkaadmin.service.KafkaAdminService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * API REST de administracion de Kafka.
 *
 * Mismo diseno que el administrador de RabbitMQ: cada objeto del cluster es un
 * recurso en plural y el verbo HTTP expresa la accion. Crear es POST sobre la
 * coleccion, borrar es DELETE sobre el elemento, consultar es GET.
 *
 * La unica diferencia es PATCH, que aqui si corresponde: cambiar retention.ms
 * de un topico es una modificacion PARCIAL de un recurso existente, no un
 * reemplazo. Usar PUT implicaria mandar la configuracion completa cada vez.
 *
 * El controlador no conoce Kafka: solo llama a KafkaAdminService.
 *
 * Todo exige rol Admin. Es infraestructura: quien pueda borrar orders.events
 * deja sin datos a reporteria y a auditoria, y en Kafka eso no se deshace.
 */
@RestController
@RequestMapping("/api/kafkaadmin")
@PreAuthorize(Roles.HAS_ADMIN)
@Tag(name = "Administracion Kafka", description = "Gestion de topicos, configuraciones y grupos de consumo")
public class KafkaAdminController {

    private final KafkaAdminService service;

    public KafkaAdminController(KafkaAdminService service) {
        this.service = service;
    }

    // ------------------------------------------------------------- cluster

    @GetMapping("/cluster")
    @Operation(summary = "Brokers, controlador y totales del cluster")
    public ClusterResponse estadoCluster() {
        return service.estadoCluster();
    }

    // ------------------------------------------------------------- topicos

    @GetMapping("/topics")
    @Operation(summary = "Lista los topicos con particiones, replicas y configuraciones")
    public List<TopicoResponse> listarTopicos(
            @RequestParam(defaultValue = "false") boolean incluirInternos) {
        return service.listarTopicos(incluirInternos);
    }

    @GetMapping("/topics/{nombre}")
    @Operation(summary = "Detalle de un topico, particion por particion")
    public TopicoResponse consultarTopico(@PathVariable String nombre) {
        return service.consultarTopico(nombre);
    }

    @PostMapping("/topics")
    @Operation(summary = "Crea un topico con particiones, replicacion y configuraciones")
    public ResponseEntity<TopicoResponse> crearTopico(@Valid @RequestBody CrearTopicoRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.crearTopico(request));
    }

    @PatchMapping("/topics/{nombre}/config")
    @Operation(summary = "Modifica configuraciones del topico (retention.ms, cleanup.policy, ...)")
    public TopicoResponse actualizarConfiguracion(
            @PathVariable String nombre,
            @Valid @RequestBody ActualizarConfiguracionRequest request) {
        return service.actualizarConfiguracion(nombre, request);
    }

    @PatchMapping("/topics/{nombre}/partitions")
    @Operation(summary = "Aumenta el numero de particiones (Kafka no permite reducirlo)")
    public TopicoResponse ampliarParticiones(
            @PathVariable String nombre,
            @Valid @RequestBody AmpliarParticionesRequest request) {
        return service.ampliarParticiones(nombre, request);
    }

    @DeleteMapping("/topics/{nombre}")
    @Operation(summary = "Elimina un topico que no sea parte de la topologia del sistema")
    public OperacionResponse eliminarTopico(@PathVariable String nombre) {
        service.eliminarTopico(nombre);
        return new OperacionResponse("eliminar", nombre, "Topico eliminado del cluster");
    }

    // ------------------------------------------------------ grupos de consumo

    @GetMapping("/consumer-groups")
    @Operation(summary = "Grupos de consumo con su consumer lag por particion")
    public List<GrupoConsumoResponse> listarGrupos() {
        return service.listarGruposConsumo();
    }

    @GetMapping("/consumer-groups/{grupo}")
    @Operation(summary = "Detalle de un grupo: miembros, asignacion de particiones y lag")
    public GrupoConsumoResponse consultarGrupo(@PathVariable String grupo) {
        return service.consultarGrupo(grupo);
    }

    @DeleteMapping("/consumer-groups/{grupo}")
    @Operation(summary = "Elimina un grupo vacio y olvida sus offsets")
    public OperacionResponse eliminarGrupo(@PathVariable String grupo) {
        service.eliminarGrupo(grupo);
        return new OperacionResponse("eliminar", grupo, "Grupo de consumo eliminado");
    }
}
