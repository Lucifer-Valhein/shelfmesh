package dev.shelfmesh.adapter.mock;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.http.JsonSupport;
import dev.shelfmesh.core.model.ChannelModels.*;
import dev.shelfmesh.core.model.Listing;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.model.Money;
import dev.shelfmesh.core.model.Order;
import dev.shelfmesh.core.model.WebhookEvent;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.core.spi.MarketplaceException;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Zero-credential stateful sandbox marketplace adapter for local development, demos,
 * and chaos/429 rate-limit testing.
 */
public final class MockSandboxAdapter implements MarketplaceAdapter {

    private final MarketplaceId id;
    private final Map<String, Listing> listings = new ConcurrentHashMap<>();
    private final Map<String, Integer> inventory = new ConcurrentHashMap<>();
    private final List<Order> orders = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, ShipmentTracking> tracking = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger(1000);
    private final AtomicInteger simulatedRateLimitFailures = new AtomicInteger(0);

    public MockSandboxAdapter() {
        this(MarketplaceId.MOCK);
    }

    public MockSandboxAdapter(MarketplaceId impersonateId) {
        this.id = impersonateId;
        orders.add(new Order(
                id.slug().toUpperCase() + "-ORD-1",
                id,
                Order.OrderStatus.PAID,
                "Alex Demo",
                "alex@example.com",
                "100 Market St, San Francisco, CA",
                Money.usd(425.00),
                List.of(new Order.OrderItem("AJ1-LOST-FOUND-10", "ITEM-1", "Air Jordan 1 Lost & Found", 1, Money.usd(425.00))),
                Instant.now().minusSeconds(60),
                Map.of("sandbox", "true")
        ));
    }

    public void failNextRequestsWithRateLimit(int count) {
        simulatedRateLimitFailures.set(count);
    }

    private void maybeTriggerChaos() {
        if (simulatedRateLimitFailures.getAndUpdate(v -> Math.max(0, v - 1)) > 0) {
            throw new MarketplaceException.RateLimitExceededException(id, Duration.ofMillis(10), "Simulated 429 burst");
        }
    }

    public void setRemoteQuantityForDriftTest(String sku, int qty) {
        inventory.put(sku, qty);
    }

    public int currentRemoteQuantity(String sku) {
        return inventory.getOrDefault(sku, 0);
    }

    @Override
    public MarketplaceId marketplaceId() {
        return id;
    }

    @Override
    public Set<AdapterCapability> capabilities() {
        return EnumSet.allOf(AdapterCapability.class);
    }

    @Override
    public RateLimitPolicy rateLimitPolicy() {
        return new RateLimitPolicy(100, 200, "In-memory sandbox adapter");
    }

    @Override
    public OAuthToken refreshToken(ChannelCredentials credentials) {
        return new OAuthToken("mock-token-" + seq.incrementAndGet(), "mock-refresh", "Bearer", Instant.now().plusSeconds(3600));
    }

    @Override
    public Listing upsertListing(ChannelCredentials credentials, Listing listing) {
        maybeTriggerChaos();
        String extId = listing.externalListingId() != null ? listing.externalListingId() : id.slug() + "-lst-" + seq.incrementAndGet();
        Listing saved = listing.withExternalId(extId, id, Listing.ListingStatus.ACTIVE);
        listings.put(extId, saved);
        inventory.put(listing.sku(), listing.quantity());
        return saved;
    }

    @Override
    public void delistListing(ChannelCredentials credentials, String externalListingId) {
        maybeTriggerChaos();
        listings.remove(externalListingId);
    }

    @Override
    public InventoryLevel syncInventory(ChannelCredentials credentials, String sku, int availableQuantity) {
        maybeTriggerChaos();
        inventory.put(sku, availableQuantity);
        return new InventoryLevel(sku, id, availableQuantity, "mock-loc-1", Instant.now());
    }

    @Override
    public InventoryLevel fetchInventory(ChannelCredentials credentials, String sku) {
        maybeTriggerChaos();
        return new InventoryLevel(sku, id, inventory.getOrDefault(sku, 0), "mock-loc-1", Instant.now());
    }

    @Override
    public List<Order> fetchOrders(ChannelCredentials credentials, Instant since) {
        maybeTriggerChaos();
        return List.copyOf(orders);
    }

    @Override
    public void pushTracking(ChannelCredentials credentials, ShipmentTracking shipment) {
        maybeTriggerChaos();
        tracking.put(shipment.externalOrderId(), shipment);
    }

    @Override
    public boolean verifyWebhook(ChannelCredentials credentials, byte[] rawBody, Map<String, String> headers) {
        String sig = HmacSigner.headerIgnoreCase(headers, "X-ShelfMesh-Signature");
        return HmacSigner.verifyHex(credentials.webhookSecret(), rawBody, sig);
    }

    @Override
    public WebhookEvent parseWebhook(byte[] rawBody, Map<String, String> headers) {
        var root = JsonSupport.parse(rawBody);
        String eventId = root.path("eventId").asText(UUID.randomUUID().toString());
        String type = root.path("type").asText("order.created");
        if ("order.created".equals(type)) {
            String orderId = root.path("orderId").asText("MOCK-ORD-99");
            String sku = root.path("sku").asText("UNKNOWN");
            int qty = root.path("quantity").asInt(1);
            double price = root.path("price").asDouble(100.0);
            Order order = new Order(
                    orderId, id, Order.OrderStatus.PAID,
                    root.path("buyer").asText("Sandbox Buyer"),
                    "buyer@example.com", "Sandbox Address",
                    Money.usd(price * qty),
                    List.of(new Order.OrderItem(sku, "line-1", sku, qty, Money.usd(price))),
                    Instant.now(), Map.of()
            );
            return new WebhookEvent.OrderCreated(eventId, id, order, Instant.now());
        }
        if ("order.cancelled".equals(type)) {
            return new WebhookEvent.OrderCancelled(
                    eventId, id, root.path("orderId").asText(),
                    root.path("sku").asText(), root.path("quantity").asInt(1), Instant.now()
            );
        }
        return new WebhookEvent.UnknownEvent(eventId, id, type, Map.of(), Instant.now());
    }
}
