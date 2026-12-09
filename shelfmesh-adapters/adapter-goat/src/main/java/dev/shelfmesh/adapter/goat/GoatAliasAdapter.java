package dev.shelfmesh.adapter.goat;

import dev.shelfmesh.core.http.AdapterHttpHelper;
import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.http.HttpTransport;
import dev.shelfmesh.core.http.JdkHttpTransport;
import dev.shelfmesh.core.http.JsonSupport;
import dev.shelfmesh.core.model.ChannelModels.*;
import dev.shelfmesh.core.model.Listing;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.model.Money;
import dev.shelfmesh.core.model.Order;
import dev.shelfmesh.core.model.WebhookEvent;
import dev.shelfmesh.core.spi.MarketplaceAdapter;

import java.time.Instant;
import java.util.*;

/**
 * Clean-room GOAT / Alias Seller API v1 adapter.
 * Supports catalog-mapped sneaker/streetwear listings, minor-unit cents pricing,
 * order confirmation/shipping, and X-Alias-Signature HMAC-SHA256 webhooks.
 */
public final class GoatAliasAdapter implements MarketplaceAdapter {

    private static final String DEFAULT_BASE = "https://api.alias.org/api/v1";
    private final HttpTransport http;

    public GoatAliasAdapter() {
        this(new JdkHttpTransport());
    }

    public GoatAliasAdapter(HttpTransport http) {
        this.http = Objects.requireNonNull(http);
    }

    @Override
    public MarketplaceId marketplaceId() {
        return MarketplaceId.GOAT;
    }

    @Override
    public Set<AdapterCapability> capabilities() {
        return EnumSet.of(
                AdapterCapability.OAUTH_REFRESH,
                AdapterCapability.LISTINGS_CRUD,
                AdapterCapability.INVENTORY_SYNC,
                AdapterCapability.ORDER_SYNC,
                AdapterCapability.FULFILLMENT_TRACKING,
                AdapterCapability.WEBHOOKS,
                AdapterCapability.BID_ASK_MARKET
        );
    }

    @Override
    public RateLimitPolicy rateLimitPolicy() {
        return new RateLimitPolicy(5, 20, "GOAT / Alias Seller API quota");
    }

    private String base(ChannelCredentials c) {
        return (c.baseUrl() != null && !c.baseUrl().isBlank()) ? c.baseUrl().replaceAll("/+$", "") : DEFAULT_BASE;
    }

    private Map<String, String> headers(ChannelCredentials c) {
        return Map.of(
                "Authorization", "Bearer " + (c.accessToken() == null ? "" : c.accessToken()),
                "Content-Type", "application/json",
                "Accept", "application/json"
        );
    }

    @Override
    public OAuthToken refreshToken(ChannelCredentials credentials) {
        if (credentials.accessToken() != null && !credentials.accessToken().isBlank() && credentials.refreshToken() == null) {
            return new OAuthToken(credentials.accessToken(), null, "Bearer", Instant.now().plusSeconds(3600));
        }
        String body = JsonSupport.toJson(Map.of(
                "grant_type", "refresh_token",
                "client_id", credentials.apiKey() == null ? "" : credentials.apiKey(),
                "client_secret", credentials.apiSecret() == null ? "" : credentials.apiSecret(),
                "refresh_token", credentials.refreshToken() == null ? "" : credentials.refreshToken()
        ));
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/oauth/token", Map.of("Content-Type", "application/json"), body)));
        var json = JsonSupport.parse(res.body());
        return new OAuthToken(
                json.path("access_token").asText(credentials.accessToken()),
                json.path("refresh_token").asText(credentials.refreshToken()),
                "Bearer",
                Instant.now().plusSeconds(json.path("expires_in").asLong(3600))
        );
    }

    @Override
    public Listing upsertListing(ChannelCredentials credentials, Listing listing) {
        Map<String, Object> payload = Map.of(
                "catalog_id", listing.attributes().getOrDefault("catalogId", listing.sku()),
                "sku", listing.sku(),
                "price_cents", String.valueOf(listing.price().toMinorUnits()),
                "size", listing.size() == null ? "10" : listing.size(),
                "condition", "NEW".equalsIgnoreCase(listing.condition()) ? "PRODUCT_CONDITION_NEW" : "PRODUCT_CONDITION_USED",
                "packaging_condition", "PACKAGING_CONDITION_GOOD_CONDITION",
                "activate", listing.status() == Listing.ListingStatus.ACTIVE
        );
        HttpTransport.HttpRequest req = listing.externalListingId() == null
                ? HttpTransport.HttpRequest.post(base(credentials) + "/listings", headers(credentials), JsonSupport.toJson(payload))
                : HttpTransport.HttpRequest.post(base(credentials) + "/listings/" + listing.externalListingId(), headers(credentials), JsonSupport.toJson(payload));
        var res = AdapterHttpHelper.checkResponse(marketplaceId(), http.send(req));
        String extId = JsonSupport.parse(res.body()).path("listing").path("id").asText("goat-" + listing.sku());
        return listing.withExternalId(extId, MarketplaceId.GOAT, listing.status());
    }

    @Override
    public void delistListing(ChannelCredentials credentials, String externalListingId) {
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.delete(base(credentials) + "/listings/" + externalListingId, headers(credentials))));
    }

    @Override
    public InventoryLevel syncInventory(ChannelCredentials credentials, String sku, int availableQuantity) {
        // Alias/GOAT represents 1 unit per active listing; quantity=0 deactivates listing cleanly
        String listingId = credentials.extra("listing:" + sku, sku);
        String action = availableQuantity > 0 ? "/activate" : "/deactivate";
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/listings/" + listingId + action, headers(credentials),
                        JsonSupport.toJson(Map.of("sku", sku, "quantity", availableQuantity)))));
        return new InventoryLevel(sku, MarketplaceId.GOAT, availableQuantity, "alias-seller", Instant.now());
    }

    @Override
    public InventoryLevel fetchInventory(ChannelCredentials credentials, String sku) {
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(base(credentials) + "/listings?sku=" + sku, headers(credentials))));
        var arr = JsonSupport.parse(res.body()).path("listings");
        int count = 0;
        if (arr.isArray()) {
            for (var n : arr) {
                if ("LISTING_STATUS_ACTIVE".equalsIgnoreCase(n.path("status").asText("LISTING_STATUS_ACTIVE"))) {
                    count += n.path("quantity").asInt(1);
                }
            }
        }
        return new InventoryLevel(sku, MarketplaceId.GOAT, count, "alias-seller", Instant.now());
    }

    @Override
    public List<Order> fetchOrders(ChannelCredentials credentials, Instant since) {
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(base(credentials) + "/orders?since=" + since, headers(credentials))));
        var arr = JsonSupport.parse(res.body()).path("orders");
        List<Order> out = new ArrayList<>();
        if (arr.isArray()) {
            for (var n : arr) out.add(mapOrder(n));
        }
        return out;
    }

    @Override
    public void pushTracking(ChannelCredentials credentials, ShipmentTracking tracking) {
        String body = JsonSupport.toJson(Map.of("carrier", tracking.carrier(), "tracking_number", tracking.trackingNumber()));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/orders/" + tracking.externalOrderId() + "/ship", headers(credentials), body)));
    }

    @Override
    public boolean verifyWebhook(ChannelCredentials credentials, byte[] rawBody, Map<String, String> headers) {
        String sig = HmacSigner.headerIgnoreCase(headers, "X-Alias-Signature");
        if (sig == null) sig = HmacSigner.headerIgnoreCase(headers, "X-Goat-Signature");
        return HmacSigner.verifyHex(credentials.webhookSecret(), rawBody, sig);
    }

    @Override
    public WebhookEvent parseWebhook(byte[] rawBody, Map<String, String> headers) {
        var root = JsonSupport.parse(rawBody);
        String eventId = root.path("event_id").asText(UUID.randomUUID().toString());
        String type = root.path("event_type").asText("order.sold");
        if (type.contains("sold") || type.contains("created")) {
            return new WebhookEvent.OrderCreated(eventId, MarketplaceId.GOAT, mapOrder(root.path("order")), Instant.now());
        }
        if (type.contains("cancel")) {
            var order = root.path("order");
            return new WebhookEvent.OrderCancelled(eventId, MarketplaceId.GOAT, order.path("id").asText(), order.path("sku").asText(), 1, Instant.now());
        }
        return new WebhookEvent.UnknownEvent(eventId, MarketplaceId.GOAT, type, Map.of(), Instant.now());
    }

    private Order mapOrder(com.fasterxml.jackson.databind.JsonNode n) {
        double price = n.path("price_cents").asLong(0) / 100.0;
        String sku = n.path("sku").asText(n.path("catalog_id").asText("UNKNOWN"));
        return new Order(
                n.path("id").asText(),
                MarketplaceId.GOAT,
                Order.OrderStatus.AWAITING_SHIPMENT,
                "GOAT Authentication Center",
                "", "",
                Money.usd(price),
                List.of(new Order.OrderItem(sku, n.path("listing_id").asText("item-1"), n.path("catalog_name").asText(sku), 1, Money.usd(price))),
                Instant.now(),
                Map.of("size", n.path("size").asText(""))
        );
    }
}
