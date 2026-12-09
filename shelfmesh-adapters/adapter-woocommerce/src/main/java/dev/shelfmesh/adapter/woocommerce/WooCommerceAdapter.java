package dev.shelfmesh.adapter.woocommerce;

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

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/**
 * Clean-room WooCommerce REST API v3 adapter.
 * Implements Consumer Key/Secret Basic Auth, Products/Orders sync,
 * and X-WC-Webhook-Signature Base64 HMAC-SHA256 webhook verification.
 */
public final class WooCommerceAdapter implements MarketplaceAdapter {

    private final HttpTransport http;

    public WooCommerceAdapter() {
        this(new JdkHttpTransport());
    }

    public WooCommerceAdapter(HttpTransport http) {
        this.http = Objects.requireNonNull(http);
    }

    @Override
    public MarketplaceId marketplaceId() {
        return MarketplaceId.WOOCOMMERCE;
    }

    @Override
    public Set<AdapterCapability> capabilities() {
        return EnumSet.of(
                AdapterCapability.LISTINGS_CRUD,
                AdapterCapability.INVENTORY_SYNC,
                AdapterCapability.ORDER_SYNC,
                AdapterCapability.FULFILLMENT_TRACKING,
                AdapterCapability.WEBHOOKS
        );
    }

    @Override
    public RateLimitPolicy rateLimitPolicy() {
        return new RateLimitPolicy(10, 30, "Self-hosted WooCommerce REST v3");
    }

    private String apiBase(ChannelCredentials c) {
        String root = (c.baseUrl() != null && !c.baseUrl().isBlank()) ? c.baseUrl().replaceAll("/+$", "") : "https://store.example.com";
        return root + "/wp-json/wc/v3";
    }

    private Map<String, String> headers(ChannelCredentials c) {
        String basic = Base64.getEncoder().encodeToString(
                ((c.apiKey() == null ? "" : c.apiKey()) + ":" + (c.apiSecret() == null ? "" : c.apiSecret())).getBytes(StandardCharsets.UTF_8));
        return Map.of(
                "Authorization", "Basic " + basic,
                "Content-Type", "application/json",
                "Accept", "application/json"
        );
    }

    @Override
    public OAuthToken refreshToken(ChannelCredentials credentials) {
        String token = Base64.getEncoder().encodeToString(
                (credentials.apiKey() + ":" + credentials.apiSecret()).getBytes(StandardCharsets.UTF_8));
        return new OAuthToken(token, null, "Basic", null);
    }

    @Override
    public Listing upsertListing(ChannelCredentials credentials, Listing listing) {
        Map<String, Object> payload = Map.of(
                "name", listing.title(),
                "sku", listing.sku(),
                "type", "simple",
                "regular_price", listing.price().amount().toPlainString(),
                "description", listing.description() == null ? "" : listing.description(),
                "manage_stock", true,
                "stock_quantity", listing.quantity(),
                "status", listing.status() == Listing.ListingStatus.ACTIVE ? "publish" : "draft"
        );
        HttpTransport.HttpRequest req = listing.externalListingId() == null
                ? HttpTransport.HttpRequest.post(apiBase(credentials) + "/products", headers(credentials), JsonSupport.toJson(payload))
                : HttpTransport.HttpRequest.put(apiBase(credentials) + "/products/" + listing.externalListingId(), headers(credentials), JsonSupport.toJson(payload));
        var res = AdapterHttpHelper.checkResponse(marketplaceId(), http.send(req));
        String extId = JsonSupport.parse(res.body()).path("id").asText("wc-" + listing.sku());
        return listing.withExternalId(extId, MarketplaceId.WOOCOMMERCE, listing.status());
    }

    @Override
    public void delistListing(ChannelCredentials credentials, String externalListingId) {
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.delete(apiBase(credentials) + "/products/" + externalListingId + "?force=false", headers(credentials))));
    }

    @Override
    public InventoryLevel syncInventory(ChannelCredentials credentials, String sku, int availableQuantity) {
        var lookup = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(apiBase(credentials) + "/products?sku=" + sku, headers(credentials))));
        var arr = JsonSupport.parse(lookup.body());
        String productId = arr.isArray() && !arr.isEmpty() ? arr.get(0).path("id").asText(sku) : sku;
        String body = JsonSupport.toJson(Map.of(
                "manage_stock", true,
                "stock_quantity", availableQuantity,
                "stock_status", availableQuantity > 0 ? "instock" : "outofstock"
        ));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.put(apiBase(credentials) + "/products/" + productId, headers(credentials), body)));
        return new InventoryLevel(sku, MarketplaceId.WOOCOMMERCE, availableQuantity, "woo-store", Instant.now());
    }

    @Override
    public InventoryLevel fetchInventory(ChannelCredentials credentials, String sku) {
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(apiBase(credentials) + "/products?sku=" + sku, headers(credentials))));
        var arr = JsonSupport.parse(res.body());
        int qty = arr.isArray() && !arr.isEmpty() ? arr.get(0).path("stock_quantity").asInt(0) : 0;
        return new InventoryLevel(sku, MarketplaceId.WOOCOMMERCE, qty, "woo-store", Instant.now());
    }

    @Override
    public List<Order> fetchOrders(ChannelCredentials credentials, Instant since) {
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(apiBase(credentials) + "/orders?after=" + since, headers(credentials))));
        var arr = JsonSupport.parse(res.body());
        List<Order> out = new ArrayList<>();
        if (arr.isArray()) {
            for (var n : arr) out.add(mapOrder(n));
        }
        return out;
    }

    @Override
    public void pushTracking(ChannelCredentials credentials, ShipmentTracking tracking) {
        String body = JsonSupport.toJson(Map.of(
                "status", "completed",
                "meta_data", List.of(
                        Map.of("key", "_tracking_provider", "value", tracking.carrier()),
                        Map.of("key", "_tracking_number", "value", tracking.trackingNumber())
                )
        ));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.put(apiBase(credentials) + "/orders/" + tracking.externalOrderId(), headers(credentials), body)));
    }

    @Override
    public boolean verifyWebhook(ChannelCredentials credentials, byte[] rawBody, Map<String, String> headers) {
        String sig = HmacSigner.headerIgnoreCase(headers, "X-WC-Webhook-Signature");
        return HmacSigner.verifyBase64(credentials.webhookSecret(), rawBody, sig);
    }

    @Override
    public WebhookEvent parseWebhook(byte[] rawBody, Map<String, String> headers) {
        String topic = Optional.ofNullable(HmacSigner.headerIgnoreCase(headers, "X-WC-Webhook-Topic")).orElse("order.created");
        String eventId = Optional.ofNullable(HmacSigner.headerIgnoreCase(headers, "X-WC-Webhook-Delivery-ID")).orElse(UUID.randomUUID().toString());
        var root = JsonSupport.parse(rawBody);
        if (topic.equals("order.created") || topic.equals("order.updated")) {
            return new WebhookEvent.OrderCreated(eventId, MarketplaceId.WOOCOMMERCE, mapOrder(root), Instant.now());
        }
        return new WebhookEvent.UnknownEvent(eventId, MarketplaceId.WOOCOMMERCE, topic, Map.of(), Instant.now());
    }

    private Order mapOrder(com.fasterxml.jackson.databind.JsonNode n) {
        String currency = n.path("currency").asText("USD");
        List<Order.OrderItem> items = new ArrayList<>();
        if (n.path("line_items").isArray()) {
            for (var li : n.path("line_items")) {
                items.add(new Order.OrderItem(
                        li.path("sku").asText("UNKNOWN"),
                        li.path("id").asText(),
                        li.path("name").asText(),
                        li.path("quantity").asInt(1),
                        Money.of(li.path("price").asDouble(0.0), currency)
                ));
            }
        }
        String buyer = (n.path("billing").path("first_name").asText("") + " " + n.path("billing").path("last_name").asText("")).trim();
        return new Order(
                n.path("id").asText(),
                MarketplaceId.WOOCOMMERCE,
                Order.OrderStatus.PAID,
                buyer.isEmpty() ? "Woo Customer" : buyer,
                n.path("billing").path("email").asText(""),
                n.path("shipping").path("address_1").asText(""),
                Money.of(n.path("total").asDouble(0.0), currency),
                items,
                Instant.now(),
                Map.of()
        );
    }
}
