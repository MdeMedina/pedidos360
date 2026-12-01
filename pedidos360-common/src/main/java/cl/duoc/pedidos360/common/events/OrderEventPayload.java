package cl.duoc.pedidos360.common.events;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * Contenido tipado de los eventos que viajan por Kafka (orders.events y
 * audit.timeline). Es el DTO del flujo de streaming.
 *
 * POR QUE UN RECORD Y NO UN Map<String, Object>
 *
 * Un mapa compila siempre, pero traslada el contrato al consumidor: cada uno
 * tiene que adivinar las claves, castear los tipos y decidir que hacer si falta
 * algo. Con tres consumidores (reporteria, auditoria y lo que venga) el mismo
 * error de tipeo se repite tres veces y no lo descubre nadie hasta produccion.
 *
 * Con un record el contrato esta escrito una vez, el compilador lo verifica, y
 * Jackson falla al deserializar en vez de entregar un null silencioso.
 *
 * POR QUE LAS ANOTACIONES DE VALIDACION
 *
 * Guia 3.3.3, "Validacion de Payloads": es la primera linea de defensa contra el
 * principio de "basura entra, basura sale". Un evento sin orderId o con un total
 * negativo corrompe los KPIs de reporteria sin lanzar ninguna excepcion. El
 * @Valid del listener convierte ese dato invalido en un fallo explicito que
 * termina en el Dead Letter Topic, donde se puede inspeccionar.
 *
 * @param orderId        pedido al que pertenece el evento
 * @param customer       dueno del pedido
 * @param status         estado alcanzado (CREATED, ACCEPTED, ...)
 * @param total          monto total del pedido
 * @param itemCount      suma de cantidades de todas las lineas
 * @param createdAt      momento de creacion del pedido (no del evento)
 * @param items          lineas del pedido; viajan dentro del evento para que
 *                       reporteria calcule "mas vendidos" sin llamar a orders
 * @param leadTimeMinutes minutos entre creacion y entrega; solo en OrderDelivered
 * @param reason         motivo de la transicion, cuando lo hay
 */
public record OrderEventPayload(

        @NotBlank(message = "orderId es obligatorio")
        String orderId,

        @NotBlank(message = "customer es obligatorio")
        String customer,

        @NotBlank(message = "status es obligatorio")
        String status,

        @NotNull(message = "total es obligatorio")
        @PositiveOrZero(message = "total no puede ser negativo")
        BigDecimal total,

        @NotNull(message = "itemCount es obligatorio")
        @PositiveOrZero(message = "itemCount no puede ser negativo")
        Integer itemCount,

        @NotNull(message = "createdAt es obligatorio")
        Instant createdAt,

        @Valid
        List<OrderLine> items,

        @PositiveOrZero(message = "leadTimeMinutes no puede ser negativo")
        Long leadTimeMinutes,

        String reason) {

    /** Las listas nulas complican a todos los consumidores; aqui se normalizan una vez. */
    public OrderEventPayload {
        items = items == null ? List.of() : List.copyOf(items);
    }

    /**
     * Una linea del pedido.
     *
     * @param sku      codigo del producto
     * @param name     nombre al momento de la venta; se copia a proposito, para que
     *                 un cambio de nombre en el catalogo no reescriba la historia
     * @param quantity unidades vendidas
     * @param subtotal precio por cantidad
     */
    public record OrderLine(

            @NotBlank(message = "sku es obligatorio")
            String sku,

            @NotBlank(message = "name es obligatorio")
            String name,

            @Positive(message = "quantity debe ser mayor que cero")
            int quantity,

            @NotNull(message = "subtotal es obligatorio")
            @PositiveOrZero(message = "subtotal no puede ser negativo")
            BigDecimal subtotal) {
    }
}
