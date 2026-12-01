package cl.duoc.pedidos360.report.service;

import java.time.Duration;
import java.time.Instant;

import cl.duoc.pedidos360.common.events.OrderEventPayload;
import cl.duoc.pedidos360.report.domain.OrderProjection;
import cl.duoc.pedidos360.report.domain.OrderProjectionRepository;
import cl.duoc.pedidos360.report.domain.ProductSales;
import cl.duoc.pedidos360.report.domain.ProductSalesRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Aplica un evento de orders.events sobre las proyecciones de lectura.
 *
 * NO conoce Kafka. Recibe el tipo de evento, cuando ocurrio y el payload ya
 * deserializado y validado; el listener se encarga del transporte. Esa frontera
 * es la que permite probar esta clase sin levantar un broker.
 *
 * El metodo es idempotente por construccion: como guarda el ULTIMO estado
 * conocido por orderId (upsert), reprocesar el mismo evento deja el mismo
 * resultado. Lo unico que no se puede acumular dos veces es la venta por
 * producto, y por eso solo se suma en OrderCreated, que ocurre una sola vez.
 */
@Service
public class ReportProjector {

    private static final Logger log = LoggerFactory.getLogger(ReportProjector.class);

    private final OrderProjectionRepository orders;
    private final ProductSalesRepository productSales;

    public ReportProjector(OrderProjectionRepository orders, ProductSalesRepository productSales) {
        this.orders = orders;
        this.productSales = productSales;
    }

    @Transactional
    public void apply(String tipoEvento, Instant ocurridoEn, OrderEventPayload payload) {
        String orderId = payload.orderId();

        boolean esNuevo = !orders.existsById(orderId);
        OrderProjection projection = orders.findById(orderId)
                .orElseGet(() -> new OrderProjection(orderId));

        // Con el DTO tipado ya no hace falta castear ni poner valores por defecto:
        // si algo faltara, la validacion lo habria rechazado antes de llegar aqui.
        projection.setCustomer(payload.customer());
        projection.setStatus(payload.status());
        projection.setTotal(payload.total());
        projection.setItemCount(payload.itemCount());
        projection.setLastEventAt(ocurridoEn);
        if (projection.getCreatedAt() == null) {
            projection.setCreatedAt(payload.createdAt());
        }

        if ("OrderDelivered".equals(tipoEvento)) {
            projection.setDeliveredAt(ocurridoEn);
            projection.setLeadTimeMinutes(payload.leadTimeMinutes() != null
                    ? payload.leadTimeMinutes()
                    : Duration.between(projection.getCreatedAt(), ocurridoEn).toMinutes());
        }
        orders.save(projection);

        if (esNuevo && "OrderCreated".equals(tipoEvento)) {
            acumularVentas(payload);
        }
        log.debug("Proyeccion actualizada: pedido={} estado={}", orderId, payload.status());
    }

    private void acumularVentas(OrderEventPayload payload) {
        for (OrderEventPayload.OrderLine linea : payload.items()) {
            ProductSales ventas = productSales.findById(linea.sku())
                    .orElseGet(() -> new ProductSales(linea.sku(), linea.name()));
            ventas.add(linea.quantity(), linea.subtotal());
            productSales.save(ventas);
        }
    }
}
