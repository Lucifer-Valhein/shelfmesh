package dev.shelfmesh.core.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Canonical marketplace order normalized across all channels.
 */
public record Order(
        String externalOrderId,
        MarketplaceId marketplace,
        OrderStatus status,
        String buyerName,
        String buyerEmail,
        String shippingAddress,
        Money total,
        List<OrderItem> items,
        Instant createdAt,
        Map<String, String> metadata
) {
    public Order {
        Objects.requireNonNull(externalOrderId, "externalOrderId must not be null");
        Objects.requireNonNull(marketplace, "marketplace must not be null");
        status = status == null ? OrderStatus.PENDING : status;
        items = items == null ? List.of() : List.copyOf(items);
        createdAt = createdAt == null ? Instant.now() : createdAt;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public record OrderItem(
            String sku,
            String externalItemId,
            String title,
            int quantity,
            Money unitPrice
    ) {
        public OrderItem {
            Objects.requireNonNull(sku, "sku must not be null");
            if (quantity <= 0) {
                throw new IllegalArgumentException("order item quantity must be > 0");
            }
        }
    }

    public enum OrderStatus {
        PENDING,
        PAID,
        AWAITING_SHIPMENT,
        SHIPPED,
        DELIVERED,
        CANCELLED,
        REFUNDED
    }
}
