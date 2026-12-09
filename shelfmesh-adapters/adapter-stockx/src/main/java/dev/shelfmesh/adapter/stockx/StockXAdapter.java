package dev.shelfmesh.adapter.stockx;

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
 * Clean-room StockX Public API v2 adapter.
 * Implements OAuth2 token refresh + x-api-key header, Selling Listings (Asks),
 * Active Orders, and X-StockX-Signature HMAC-SHA256 webhook verification.
 */
public final class StockXAdapter implements MarketplaceAdapter {

    private static final String DEFAULT_BASE = "https://api.stockx.com/v2";
    private final HttpTransport http;

    public StockXAdapter() {
        this(new JdkHttpTransport());
    }

    public StockXAdapter(HttpTransport http) {
        this.http = Objects.requireNonNull(http);
    }

    @Override
    public MarketplaceId marketplaceId() {
        return MarketplaceId.STOCKX;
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
        return new RateLimitPolicy(2, 10, "StockX Public API v2 selling rate limit");
    }

    private String base(ChannelCredentials c) {
        return (c.baseUrl() != null && !c.baseUrl().isBlank()) ? c.baseUrl().replaceAll("/+$", "") : DEFAULT_BASE;
    }

    private Map<String, String> headers(ChannelCredentials c) {
        return Map.of(
                "Authorization", "Bearer " + (c.accessToken() == null ? "" : c.accessToken()),
                "x-api-key", c.apiKey() == null ? "" : c.apiKey(),
                "Content-Type", "application/json",
                "Accept", "application/json"
        );
    }

    @Override
    public OAuthToken refreshToken(ChannelCredentials credentials) {
        String authUrl = credentials.extra("oauthUrl", "https://accounts.stockx.com/oauth/token");
        String body = JsonSupport.toJson(Map.of(
                "grant_type", "refresh_token",
                "client_id", credentials.apiKey() == null ? "" : credentials.apiKey(),
                "client_secret", credentials.apiSecret() == null ? "" : credentials.apiSecret(),
                "refresh_token", credentials.refreshToken() == null ? "" : credentials.refreshToken(),
                "audience", "gateway.stockx.com"
        ));
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(authUrl, Map.of("Content-Type", "application/json"), body)));
        var json = JsonSupport.parse(res.body());
        return new OAuthToken(
                json.path("access_token").asText(),
                json.path("refresh_token").asText(credentials.refreshToken()),
                "Bearer",
                Instant.now().plusSeconds(json.path("expires_in").asLong(43200))
        );
    }

    @Override
    public Listing upsertListing(ChannelCredentials credentials, Listing listing) {
        Map<String, Object> body = Map.of(
                "variantId", listing.attributes().getOrDefault("variantId", listing.sku()),
                "amount", listing.price().amount().toPlainString(),
                "currencyCode", listing.price().currency(),
                "active", listing.status() == Listing.ListingStatus.ACTIVE
        );
        HttpTransport.HttpRequest req = listing.externalListingId() == null
                ? HttpTransport.HttpRequest.post(base(credentials) + "/selling/listings", headers(credentials), JsonSupport.toJson(body))
                : HttpTransport.HttpRequest.patch(base(credentials) + "/selling/listings/" + listing.externalListingId(), headers(credentials), JsonSupport.toJson(body));
        var res = AdapterHttpHelper.checkResponse(marketplaceId(), http.send(req));
        String listingId = JsonSupport.parse(res.body()).path("listingId").asText("sx-" + listing.sku());
        return listing.withExternalId(listingId, MarketplaceId.STOCKX, listing.status());
    }

    @Override
    public void delistListing(ChannelCredentials credentials, String externalListingId) {
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.delete(base(credentials) + "/selling/listings/" + externalListingId, headers(credentials))));
    }

    @Override
    public InventoryLevel syncInventory(ChannelCredentials credentials, String sku, int availableQuantity) {
        String listingId = credentials.extra("listing:" + sku, sku);
        String action = availableQuantity > 0 ? "/activate" : "/deactivate";
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.put(base(credentials) + "/selling/listings/" + listingId + action,
                        headers(credentials), JsonSupport.toJson(Map.of("quantity", availableQuantity)))));
        return new InventoryLevel(sku, MarketplaceId.STOCKX, availableQuantity, "stockx-ask", Instant.now());
    }

    @Override
    public InventoryLevel fetchInventory(ChannelCredentials credentials, String sku) {
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(base(credentials) + "/selling/listings?sku=" + sku, headers(credentials))));
        var arr = JsonSupport.parse(res.body()).path("listings");
        int active = 0;
        if (arr.isArray()) {
            for (var n : arr) {
                if ("ACTIVE".equalsIgnoreCase(n.path("status").asText("ACTIVE"))) {
                    active += n.path("quantity").asInt(1);
                }
            }
        }
        return new InventoryLevel(sku, MarketplaceId.STOCKX, active, "stockx-ask", Instant.now());
    }

    @Override
    public List<Order> fetchOrders(ChannelCredentials credentials, Instant since) {
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(base(credentials) + "/selling/orders/active?fromDate=" + since, headers(credentials))));
        var arr = JsonSupport.parse(res.body()).path("orders");
        List<Order> out = new ArrayList<>();
        if (arr.isArray()) {
            for (var n : arr) out.add(mapOrder(n));
        }
        return out;
    }

    @Override
    public void pushTracking(ChannelCredentials credentials, ShipmentTracking tracking) {
        String body = JsonSupport.toJson(Map.of("carrier", tracking.carrier(), "trackingNumber", tracking.trackingNumber()));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/selling/orders/" + tracking.externalOrderId() + "/ship", headers(credentials), body)));
    }

    @Override
    public boolean verifyWebhook(ChannelCredentials credentials, byte[] rawBody, Map<String, String> headers) {
        String sig = HmacSigner.headerIgnoreCase(headers, "X-StockX-Signature");
        return HmacSigner.verifyHex(credentials.webhookSecret(), rawBody, sig);
    }

    @Override
    public WebhookEvent parseWebhook(byte[] rawBody, Map<String, String> headers) {
        var root = JsonSupport.parse(rawBody);
        String eventId = root.path("eventId").asText(UUID.randomUUID().toString());
        String type = root.path("eventType").asText("ORDER_CREATED");
        if (type.contains("CREATED") || type.contains("SOLD")) {
            return new WebhookEvent.OrderCreated(eventId, MarketplaceId.STOCKX, mapOrder(root.path("data")), Instant.now());
        }
        if (type.contains("CANCEL")) {
            var d = root.path("data");
            return new WebhookEvent.OrderCancelled(eventId, MarketplaceId.STOCKX, d.path("orderNumber").asText(), d.path("sku").asText(), 1, Instant.now());
        }
        return new WebhookEvent.UnknownEvent(eventId, MarketplaceId.STOCKX, type, Map.of(), Instant.now());
    }

    private Order mapOrder(com.fasterxml.jackson.databind.JsonNode n) {
        String currency = n.path("currencyCode").asText("USD");
        double amount = n.path("amount").asDouble(0.0);
        String sku = n.path("sku").asText(n.path("variant").path("variantValue").asText("UNKNOWN"));
        return new Order(
                n.path("orderNumber").asText(),
                MarketplaceId.STOCKX,
                Order.OrderStatus.AWAITING_SHIPMENT,
                "StockX Verification Center",
                "", "",
                Money.of(amount, currency),
                List.of(new Order.OrderItem(sku, n.path("listingId").asText("sx-1"), n.path("product").path("productName").asText(sku), 1, Money.of(amount, currency))),
                Instant.now(),
                Map.of()
        );
    }
}
