package dev.shelfmesh.core.webhook;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.http.HttpTransport;
import dev.shelfmesh.core.http.JdkHttpTransport;
import dev.shelfmesh.core.http.JsonSupport;
import dev.shelfmesh.core.model.WebhookEvent;
import dev.shelfmesh.core.storage.StorageSpi.OutboundWebhookStore;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;

/**
 * Dispatches normalized canonical events (e.g. {@code order.created}, {@code order.cancelled}, {@code inventory.changed})
 * from any of the 9 marketplaces to customer ERP/WMS webhook endpoints signed with {@code X-ShelfMesh-Signature}.
 */
public final class OutboundWebhookDispatcher {

    public record DeliveryResult(String subscriptionId, String url, int statusCode, boolean delivered, String error) {}

    private final HttpTransport http;

    public OutboundWebhookDispatcher() {
        this(new JdkHttpTransport());
    }

    public OutboundWebhookDispatcher(HttpTransport http) {
        this.http = Objects.requireNonNull(http);
    }

    public List<DeliveryResult> dispatch(
            List<OutboundWebhookStore.OutboundSubscription> subscriptions,
            String tenantId,
            WebhookEvent event
    ) {
        if (subscriptions == null || subscriptions.isEmpty()) return List.of();

        String eventType = switch (event) {
            case WebhookEvent.OrderCreated _ -> "order.created";
            case WebhookEvent.OrderCancelled _ -> "order.cancelled";
            case WebhookEvent.InventoryChanged _ -> "inventory.changed";
            case WebhookEvent.ListingUpdated _ -> "listing.updated";
            case WebhookEvent.UnknownEvent _ -> "marketplace.event";
        };

        String payload = JsonSupport.toJson(Map.of(
                "deliveryId", UUID.randomUUID().toString(),
                "tenantId", tenantId,
                "eventType", eventType,
                "marketplace", event.marketplace().slug(),
                "eventId", event.eventId(),
                "timestamp", Instant.now().toString(),
                "event", event
        ));
        byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);

        List<DeliveryResult> results = Collections.synchronizedList(new ArrayList<>());
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (var sub : subscriptions) {
                if (!sub.active()) continue;
                futures.add(exec.submit(() -> {
                    try {
                        String sig = "sha256=" + HmacSigner.hmacSha256Hex(sub.signingSecret(), payloadBytes);
                        var res = http.send(HttpTransport.HttpRequest.post(
                                sub.targetUrl(),
                                Map.of(
                                        "Content-Type", "application/json",
                                        "X-ShelfMesh-Event", eventType,
                                        "X-ShelfMesh-Marketplace", event.marketplace().slug(),
                                        "X-ShelfMesh-Signature", sig
                                ),
                                payload
                        ));
                        results.add(new DeliveryResult(sub.subscriptionId(), sub.targetUrl(), res.statusCode(), res.is2xx(),
                                res.is2xx() ? null : "HTTP " + res.statusCode()));
                    } catch (Exception ex) {
                        results.add(new DeliveryResult(sub.subscriptionId(), sub.targetUrl(), 0, false, ex.getMessage()));
                    }
                }));
            }
            for (var f : futures) f.get();
        } catch (Exception e) {
            throw new RuntimeException("Outbound webhook dispatch interrupted", e);
        }
        return List.copyOf(results);
    }
}
