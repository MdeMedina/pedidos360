export type OrderStatus =
  | 'CREATED'
  | 'ACCEPTED'
  | 'PREPARING'
  | 'DISPATCHED'
  | 'DELIVERED'
  | 'CANCELLED';

export type Role = 'ADMIN' | 'OPERATOR' | 'CUSTOMER' | 'AUDITOR';

export interface Me {
  username: string;
  displayName: string | null;
  roles: Role[];
  audience: string[];
  issuer: string | null;
  expiresAt: string;
  scopes: string[];
}

export interface Product {
  id: number;
  sku: string;
  name: string;
  description: string | null;
  price: number;
  stock: number;
  active: boolean;
  updatedAt: string;
}

export interface ProductRequest {
  sku: string;
  name: string;
  description?: string | null;
  price: number;
  stock: number;
  active?: boolean;
}

export interface OrderLine {
  sku: string;
  name: string;
  unitPrice: number;
  quantity: number;
  subtotal: number;
}

export interface Order {
  id: string;
  customer: string;
  deliveryAddress: string | null;
  notes: string | null;
  status: OrderStatus;
  allowedTransitions: OrderStatus[];
  total: number;
  createdAt: string;
  acceptedAt: string | null;
  deliveredAt: string | null;
  updatedAt: string;
  lastUpdatedBy: string | null;
  leadTimeMinutes: number | null;
  items: OrderLine[];
}

export interface CreateOrderRequest {
  deliveryAddress?: string | null;
  notes?: string | null;
  customer?: string | null;
  items: { sku: string; quantity: number }[];
}

export interface DashboardSummary {
  username: string;
  roles: Role[];
  totalOrders: number;
  ordersByStatus: Record<string, number>;
  activeOrders: number;
  revenue: number;
  recentOrders: Order[];
  kpis?: Kpis;
}

export interface Kpis {
  totalOrders: number;
  activeOrders: number;
  deliveredOrders: number;
  cancelledOrders: number;
  revenue: number;
  averageTicket: number;
  averageLeadTimeMinutes: number | null;
  ordersByStatus: Record<string, number>;
  generatedAt: string;
}

export interface SalesByHour {
  hour: string;
  amount: number;
  orders: number;
}

export interface LeadTimeReport {
  samples: number;
  averageMinutes: number | null;
  minMinutes: number | null;
  maxMinutes: number | null;
  detail: { orderId: string; deliveredAt: string; leadTimeMinutes: number }[];
}

export interface TopProduct {
  sku: string;
  name: string;
  quantity: number;
  revenue: number;
}

export interface AuditEvent {
  id: number;
  eventId: string;
  type: string;
  orderId: string | null;
  actor: string | null;
  occurredAt: string;
  traceId: string | null;
  correlationId: string | null;
  payload: string;
}

export interface ApiError {
  timestamp: string;
  status: number;
  error: string;
  message: string;
  detail?: string;
}

// ---- administración de RabbitMQ (EP3) ----

export interface QueueInfo {
  name: string;
  messageCount: number;
  consumerCount: number;
}

export interface CreateQueueRequest {
  name: string;
  durable?: boolean;
  exclusive?: boolean;
  autoDelete?: boolean;
  arguments?: Record<string, unknown>;
}

export interface CreateExchangeRequest {
  name: string;
  type: 'direct' | 'topic' | 'fanout' | 'headers';
  durable?: boolean;
  autoDelete?: boolean;
}

export interface BindingRequest {
  queue: string;
  exchange: string;
  routingKey?: string;
}

export interface OperationResponse {
  resource: string;
  name: string;
  operation: string;
  detail: string;
}

// ---------------------------------------------------------------- Kafka (EP5)

/** Una particion con su lider, sus replicas y los offsets vivos. */
export interface KafkaPartition {
  particion: number;
  lider: number;
  replicas: number[];
  enSincronia: number[];
  offsetInicial: number;
  offsetFinal: number;
}

export interface KafkaTopic {
  nombre: string;
  particiones: number;
  replicacion: number;
  interno: boolean;
  /** Parte de la topologia del Caso 0: la API no deja eliminarlo. */
  protegido: boolean;
  mensajesAproximados: number;
  detalleParticiones: KafkaPartition[];
  configuraciones: Record<string, string>;
}

/** Consumer lag de una particion: cuanto le falta al grupo para ponerse al dia. */
export interface KafkaLagParticion {
  topico: string;
  particion: number;
  offsetActual: number;
  offsetFinal: number;
  lag: number;
  miembro: string;
}

export interface KafkaConsumerGroup {
  grupo: string;
  estado: string;
  miembros: number;
  lagTotal: number;
  detalle: KafkaLagParticion[];
}

export interface KafkaBroker {
  id: number;
  host: string;
  puerto: number;
  controlador: boolean;
}

export interface KafkaCluster {
  clusterId: string;
  brokers: number;
  detalleBrokers: KafkaBroker[];
  topicos: number;
  gruposConsumo: number;
}

export interface CrearTopicoRequest {
  nombre: string;
  particiones: number;
  replicacion: number;
  configuraciones: Record<string, string>;
}

export interface ActualizarConfiguracionRequest {
  configuraciones: Record<string, string>;
}

export interface AmpliarParticionesRequest {
  particiones: number;
}

export interface OperacionResponse {
  operacion: string;
  objetivo: string;
  detalle: string;
}
