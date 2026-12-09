package dev.shelfmesh.core.model;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * Normalized webhook events emitted by all marketplace adapters.
 * Uses Java 25 sealed interfaces for exhaustive switch pattern matching.
 */
public sealed interface WebhookEvent
        permits WebhookEvent.OrderCreated,
                WebhookEvent.OrderCancelled,
                WebhookEvent.InventoryChanged,
                WebhookEvent.ListingUpdated,
                WebhookEvent.UnknownEvent {

    String eventId();
    MarketplaceId marketplace();
    Instant receivedAt();

    record OrderCreated(
            String eventId,
            MarketplaceId marketplace,
            Order order,
            Instant receivedAt
    ) implements WebhookEvent {
        public OrderCreated {
            Objects.requireNonNull(eventId);
            Objects.requireNonNull(marketplace);
            Objects.requireNonNull(order);
            receivedAt = receivedAt == null ? Instant.now() : receivedAt;
        }
    }

    record OrderCancelled(
            String eventId,
            MarketplaceId marketplace,
            String externalOrderId,
            String sku,
            int restoredQuantity,
            Instant receivedAt
    ) implements WebhookEvent {
        public OrderCancelled {
            Objects.requireNonNull(eventId);
            Objects.requireNonNull(marketplace);
            Objects.requireNonNull(externalOrderId);
            receivedAt = receivedAt == null ? Instant.now() : receivedAt;
        }
    }

    record InventoryChanged(
            String eventId,
            MarketplaceId marketplace,
            String sku,
            int newQuantity,
            Instant receivedAt
    ) implements WebhookEvent {
        public InventoryChanged {
            Objects.requireNonNull(eventId);
            Objects.requireNonNull(marketplace);
            Objects.requireNonNull(sku);
            receivedAt = receivedAt == null ? Instant.now() : receivedAt;
        }
    }

    record ListingUpdated(
            String eventId,
            MarketplaceId marketplace,
            String sku,
            String externalListingId,
            Listing.ListingStatus status,
            Instant receivedAt
    ) implements WebhookEvent {
        public ListingUpdated {
            Objects.requireNonNull(eventId);
            Objects.requireNonNull(marketplace);
            receivedAt = receivedAt == null ? Instant.now() : receivedAt;
        }
    }

    record UnknownEvent(
            String eventId,
            MarketplaceId marketplace,
            String rawTopic,
            Map<String, Object> rawPayload,
            Instant receivedAt
    ) implements WebhookEvent {
        public UnknownEvent {
            Objects.requireNonNull(eventId);
            Objects.requireNonNull(marketplace);
            rawPayload = rawPayload == null ? Map.of() : Map.copyOf(rawPayload);
            receivedAt = receivedAt == null ? Instant.now() : receivedAt;
        }
    }
}
