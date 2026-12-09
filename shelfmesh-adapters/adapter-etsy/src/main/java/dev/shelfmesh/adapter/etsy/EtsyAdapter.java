package dev.shelfmesh.adapter.etsy;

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
 * Clean-room Etsy Open API v3 adapter.
 * Supports x-api-key + OAuth2 Bearer refresh, Shop Listings, Listing Inventory,
 * Shop Receipts (Orders), Shipment Tracking, and HMAC-SHA256 webhook verification.
 */
public final class EtsyAdapter implements MarketplaceAdapter {

    private static final String DEFAULT_BASE = "https://openapi.etsy.com/v3";
    private final HttpTransport http;

    public EtsyAdapter() {
        this(new JdkHttpTransport());
    }

    public EtsyAdapter(HttpTransport http) {
        this.http = Objects.requireNonNull(http);
    }

    @Override
    public MarketplaceId marketplaceId() {
        return MarketplaceId.ETSY;
    }

    @Override
    public Set<AdapterCapability> capabilities() {
        return EnumSet.of(
                AdapterCapability.OAUTH_REFRESH,
                AdapterCapability.LISTINGS_CRUD,
                AdapterCapability.INVENTORY_SYNC,
                AdapterCapability.ORDER_SYNC,
                AdapterCapability.FULFILLMENT_TRACKING,
                AdapterCapability.WEBHOOKS
        );
    }

    @Override
    public RateLimitPolicy rateLimitPolicy() {
        return new RateLimitPolicy(10, 20, "Etsy Open API v3 (10 req/s, 10,000 req/day)");
    }

    private String base(ChannelCredentials c) {
        return (c.baseUrl() != null && !c.baseUrl().isBlank()) ? c.baseUrl().replaceAll("/+$", "") : DEFAULT_BASE;
    }

    private String shopId(ChannelCredentials c) {
        return c.extra("shopId", "10001");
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
        String body = JsonSupport.toJson(Map.of(
                "grant_type", "refresh_token",
                "client_id", credentials.apiKey() == null ? "" : credentials.apiKey(),
                "refresh_token", credentials.refreshToken() == null ? "" : credentials.refreshToken()
        ));
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/public/oauth/token", Map.of("Content-Type", "application/json"), body)));
        var json = JsonSupport.parse(res.body());
        return new OAuthToken(
                json.path("access_token").asText(),
                json.path("refresh_token").asText(credentials.refreshToken()),
                "Bearer",
                Instant.now().plusSeconds(json.path("expires_in").asLong(3600))
        );
    }

    @Override
    public Listing upsertListing(ChannelCredentials credentials, Listing listing) {
        Map<String, Object> payload = Map.of(
                "title", listing.title(),
                "description", listing.description() == null ? listing.title() : listing.description(),
                "quantity", listing.quantity(),
                "price", listing.price().amount().doubleValue(),
                "who_made", "someone_else",
                "when_made", "2020_2025",
                "taxonomy_id", Integer.parseInt(credentials.extra("taxonomyId", "1")),
                "sku", List.of(listing.sku())
        );
        String url = listing.externalListingId() == null
                ? base(credentials) + "/application/shops/" + shopId(credentials) + "/listings"
                : base(credentials) + "/application/shops/" + shopId(credentials) + "/listings/" + listing.externalListingId();
        var req = listing.externalListingId() == null
                ? HttpTransport.HttpRequest.post(url, headers(credentials), JsonSupport.toJson(payload))
                : HttpTransport.HttpRequest.patch(url, headers(credentials), JsonSupport.toJson(payload));
        var res = AdapterHttpHelper.checkResponse(marketplaceId(), http.send(req));
        String extId = JsonSupport.parse(res.body()).path("listing_id").asText("etsy-" + listing.sku());
        return listing.withExternalId(extId, MarketplaceId.ETSY, listing.status());
    }

    @Override
    public void delistListing(ChannelCredentials credentials, String externalListingId) {
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.delete(base(credentials) + "/application/listings/" + externalListingId, headers(credentials))));
    }

    @Override
    public InventoryLevel syncInventory(ChannelCredentials credentials, String sku, int availableQuantity) {
        String listingId = credentials.extra("listing:" + sku, sku);
        String body = JsonSupport.toJson(Map.of("products", List.of(Map.of(
                "sku", sku,
                "offerings", List.of(Map.of("quantity", availableQuantity, "is_enabled", availableQuantity > 0))
        ))));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.put(base(credentials) + "/application/listings/" + listingId + "/inventory", headers(credentials), body)));
        return new InventoryLevel(sku, MarketplaceId.ETSY, availableQuantity, "etsy-shop-" + shopId(credentials), Instant.now());
    }

    @Override
    public InventoryLevel fetchInventory(ChannelCredentials credentials, String sku) {
        String listingId = credentials.extra("listing:" + sku, sku);
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(base(credentials) + "/application/listings/" + listingId + "/inventory", headers(credentials))));
        var products = JsonSupport.parse(res.body()).path("products");
        int qty = 0;
        if (products.isArray() && !products.isEmpty()) {
            var offerings = products.get(0).path("offerings");
            if (offerings.isArray() && !offerings.isEmpty()) {
                qty = offerings.get(0).path("quantity").asInt(0);
            }
        }
        return new InventoryLevel(sku, MarketplaceId.ETSY, qty, "etsy-shop-" + shopId(credentials), Instant.now());
    }

    @Override
    public List<Order> fetchOrders(ChannelCredentials credentials, Instant since) {
        String url = base(credentials) + "/application/shops/" + shopId(credentials) + "/receipts?min_created=" + since.getEpochSecond();
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(url, headers(credentials))));
        var arr = JsonSupport.parse(res.body()).path("results");
        List<Order> out = new ArrayList<>();
        if (arr.isArray()) {
            for (var n : arr) out.add(mapReceipt(n));
        }
        return out;
    }

    @Override
    public void pushTracking(ChannelCredentials credentials, ShipmentTracking tracking) {
        String url = base(credentials) + "/application/shops/" + shopId(credentials) + "/receipts/" + tracking.externalOrderId() + "/tracking";
        String body = JsonSupport.toJson(Map.of("carrier_name", tracking.carrier(), "tracking_code", tracking.trackingNumber()));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(url, headers(credentials), body)));
    }

    @Override
    public boolean verifyWebhook(ChannelCredentials credentials, byte[] rawBody, Map<String, String> headers) {
        String sig = HmacSigner.headerIgnoreCase(headers, "X-Etsy-Signature");
        return HmacSigner.verifyHex(credentials.webhookSecret(), rawBody, sig);
    }

    @Override
    public WebhookEvent parseWebhook(byte[] rawBody, Map<String, String> headers) {
        var root = JsonSupport.parse(rawBody);
        String eventId = root.path("event_id").asText(UUID.randomUUID().toString());
        String type = root.path("event_type").asText("receipt.created");
        if (type.contains("receipt") || type.contains("order")) {
            return new WebhookEvent.OrderCreated(eventId, MarketplaceId.ETSY, mapReceipt(root.path("receipt")), Instant.now());
        }
        return new WebhookEvent.UnknownEvent(eventId, MarketplaceId.ETSY, type, Map.of(), Instant.now());
    }

    private Order mapReceipt(com.fasterxml.jackson.databind.JsonNode n) {
        var grand = n.path("grandtotal");
        String currency = grand.path("currency_code").asText("USD");
        double divisor = grand.path("divisor").asDouble(100.0);
        double total = grand.path("amount").asDouble(0.0) / (divisor == 0 ? 100.0 : divisor);
        List<Order.OrderItem> items = new ArrayList<>();
        if (n.path("transactions").isArray()) {
            for (var tx : n.path("transactions")) {
                double pDiv = tx.path("price").path("divisor").asDouble(100.0);
                double p = tx.path("price").path("amount").asDouble(0.0) / (pDiv == 0 ? 100.0 : pDiv);
                items.add(new Order.OrderItem(
                        tx.path("sku").asText("UNKNOWN"),
                        tx.path("transaction_id").asText(),
                        tx.path("title").asText(),
                        tx.path("quantity").asInt(1),
                        Money.of(p, currency)
                ));
            }
        }
        return new Order(
                n.path("receipt_id").asText(),
                MarketplaceId.ETSY,
                Order.OrderStatus.PAID,
                n.path("name").asText("Etsy Buyer"),
                n.path("buyer_email").asText(""),
                n.path("formatted_address").asText(""),
                Money.of(total, currency),
                items,
                Instant.now(),
                Map.of()
        );
    }
}
