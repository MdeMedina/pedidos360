import { Component, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Observable } from 'rxjs';

import { ApiService } from '../../core/api.service';
import {
  CrearTopicoRequest,
  KafkaCluster,
  KafkaConsumerGroup,
  KafkaTopic,
  OperacionResponse,
} from '../../core/models';
import { describeApiError } from '../../shared/api-error';

/** Politicas de limpieza que admite Kafka. */
type CleanupPolicy = 'delete' | 'compact' | 'compact,delete';

/**
 * EP5 — pantalla de administracion de Kafka.
 *
 * Consume ms-pedidos360-kafkaadmin a traves del BFF. Muestra el estado real del
 * cluster —brokers, topicos con sus particiones y replicas, y el consumer lag de
 * cada grupo— y permite crear topicos, cambiar su retencion y ampliar sus
 * particiones sin entrar a Kafka UI ni a la CLI.
 *
 * Ruta protegida con rol Admin. El guard es solo experiencia de usuario: el
 * backend vuelve a exigir Admin en cada endpoint.
 */
@Component({
  selector: 'app-kafkaadmin',
  imports: [FormsModule],
  templateUrl: './kafkaadmin.html',
  styleUrl: './kafkaadmin.css',
})
export class KafkaAdminPage {
  private readonly api = inject(ApiService);

  readonly cluster = signal<KafkaCluster | null>(null);
  readonly topics = signal<KafkaTopic[]>([]);
  readonly groups = signal<KafkaConsumerGroup[]>([]);

  readonly loading = signal(true);
  readonly busy = signal(false);
  readonly error = signal<string | null>(null);
  readonly info = signal<string | null>(null);

  /** Topico cuyo detalle de particiones esta desplegado. */
  readonly expandido = signal<string | null>(null);

  readonly cleanupPolicies: CleanupPolicy[] = ['delete', 'compact', 'compact,delete'];

  // ---- formularios ----

  readonly topicForm = signal<CrearTopicoRequest>(this.topicoVacio());
  readonly retencionDias = signal(7);
  readonly cleanupPolicy = signal<CleanupPolicy>('delete');

  /** Topico seleccionado para reconfigurar, y los valores a aplicarle. */
  readonly configTopic = signal('');
  readonly configRetencionDias = signal(7);
  readonly configPolicy = signal<CleanupPolicy>('delete');
  readonly nuevasParticiones = signal(6);

  // ---- derivados ----

  /**
   * Lag total del sistema. Es LA metrica de salud del pipeline (guia 3.3.1):
   * cerca de cero significa tiempo real; creciendo, que el productor va mas
   * rapido que el consumidor.
   */
  readonly lagTotal = computed(() =>
    this.groups().reduce((suma, g) => suma + g.lagTotal, 0),
  );

  readonly gruposConLag = computed(() => this.groups().filter((g) => g.lagTotal > 0));

  /** Topicos de mensajes fallidos. Que tengan contenido es la senal de alarma. */
  readonly deadLetterTopics = computed(() =>
    this.topics().filter((t) => t.nombre.endsWith('.DLT')),
  );

  readonly mensajesEnDlt = computed(() =>
    this.deadLetterTopics().reduce((suma, t) => suma + t.mensajesAproximados, 0),
  );

  /**
   * Particiones sin replicas suficientes: las que tienen menos replicas en
   * sincronia que replicas totales. Significa que un broker se quedo atras.
   */
  readonly particionesDegradadas = computed(() =>
    this.topics().flatMap((t) =>
      t.detalleParticiones
        .filter((p) => p.enSincronia.length < p.replicas.length)
        .map((p) => `${t.nombre}-${p.particion}`),
    ),
  );

  constructor() {
    this.load();
  }

  load(): void {
    this.loading.set(true);
    this.api.kafkaCluster().subscribe({
      next: (cluster) => {
        this.cluster.set(cluster);
        this.error.set(null);
        this.cargarTopicosYGrupos();
      },
      error: (err) => {
        this.error.set(describeApiError(err));
        this.loading.set(false);
      },
    });
  }

  private cargarTopicosYGrupos(): void {
    this.api.kafkaTopics().subscribe({
      next: (topics) => {
        this.topics.set(topics);
        this.api.kafkaConsumerGroups().subscribe({
          next: (groups) => {
            this.groups.set(groups);
            this.loading.set(false);
          },
          error: (err) => {
            this.error.set(describeApiError(err));
            this.loading.set(false);
          },
        });
      },
      error: (err) => {
        this.error.set(describeApiError(err));
        this.loading.set(false);
      },
    });
  }

  // ---- presentacion ----

  alternarDetalle(nombre: string): void {
    this.expandido.update((actual) => (actual === nombre ? null : nombre));
  }

  esDlt(nombre: string): boolean {
    return nombre.endsWith('.DLT');
  }

  /** Una particion sana tiene tantas replicas en sincronia como replicas. */
  particionSana(replicas: number[], enSincronia: number[]): boolean {
    return enSincronia.length === replicas.length;
  }

  retencionLegible(topic: KafkaTopic): string {
    const ms = Number(this.configuracion(topic, 'retention.ms', ''));
    if (!ms || Number.isNaN(ms)) {
      return 'por defecto del broker';
    }
    const dias = ms / 86_400_000;
    return dias >= 1 ? `${dias} d` : `${Math.round(ms / 60_000)} min`;
  }

  /**
   * Lectura segura de una configuracion del topico.
   *
   * El indexado de un Record devuelve string para TypeScript, pero la clave
   * puede no existir: un topico creado sin cleanup.policy hereda la del broker
   * y no la trae en su mapa. El metodo convierte ese hueco en un guion visible
   * en vez de un "undefined" en pantalla.
   */
  configuracion(topic: KafkaTopic, clave: string, porDefecto = '—'): string {
    const valor: string | undefined = topic.configuraciones[clave];
    return valor ?? porDefecto;
  }

  configuracionesDe(topic: KafkaTopic): Array<{ clave: string; valor: string }> {
    return Object.entries(topic.configuraciones).map(([clave, valor]) => ({ clave, valor }));
  }

  // ---- acciones ----

  crearTopico(): void {
    const form = this.topicForm();
    const body: CrearTopicoRequest = {
      ...form,
      configuraciones: {
        'cleanup.policy': this.cleanupPolicy(),
        'retention.ms': String(this.retencionDias() * 86_400_000),
      },
    };
    this.ejecutar(this.api.createTopic(body), () => {
      this.topicForm.set(this.topicoVacio());
      this.retencionDias.set(7);
      this.cleanupPolicy.set('delete');
    });
  }

  aplicarConfiguracion(): void {
    const nombre = this.configTopic();
    if (!nombre) {
      return;
    }
    this.ejecutar(
      this.api.updateTopicConfig(nombre, {
        configuraciones: {
          'cleanup.policy': this.configPolicy(),
          'retention.ms': String(this.configRetencionDias() * 86_400_000),
        },
      }),
    );
  }

  ampliarParticiones(): void {
    const nombre = this.configTopic();
    if (!nombre) {
      return;
    }
    this.ejecutar(
      this.api.growTopicPartitions(nombre, { particiones: this.nuevasParticiones() }),
    );
  }

  eliminarTopico(nombre: string): void {
    this.ejecutar(this.api.deleteTopic(nombre));
  }

  eliminarGrupo(grupo: string): void {
    this.ejecutar(this.api.deleteConsumerGroup(grupo));
  }

  patchTopic(field: keyof CrearTopicoRequest, value: unknown): void {
    this.topicForm.update((f) => ({ ...f, [field]: value }) as CrearTopicoRequest);
  }

  private topicoVacio(): CrearTopicoRequest {
    return { nombre: '', particiones: 3, replicacion: 3, configuraciones: {} };
  }

  /**
   * Un solo camino para todas las mutaciones: ejecuta, muestra el resultado y
   * recarga el estado del cluster. La validacion de fondo la hace el backend con
   * los DTO anotados, asi que los mensajes de error vienen ya redactados.
   */
  private ejecutar<T extends OperacionResponse | KafkaTopic>(
    operacion: Observable<T>,
    onSuccess?: () => void,
  ): void {
    this.busy.set(true);
    this.error.set(null);
    operacion.subscribe({
      next: (res) => {
        this.info.set(
          'detalle' in res ? res.detalle : `Tópico ${res.nombre} listo (${res.particiones} particiones)`,
        );
        onSuccess?.();
        this.busy.set(false);
        this.load();
      },
      error: (err) => {
        this.error.set(describeApiError(err));
        this.info.set(null);
        this.busy.set(false);
      },
    });
  }
}
