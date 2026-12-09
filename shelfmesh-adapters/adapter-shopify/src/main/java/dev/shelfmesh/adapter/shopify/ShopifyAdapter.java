package dev.shelfmesh.adapter.shopify;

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
 * Clean-room Shopify Admin API adapter (2025-01).
 * Implements X-Shopify-Access-Token auth, Product/Inventory/Order/Fulfillment sync,
 * and constant-time X-Shopify-Hmac-Sha256 Base64 webhook verification.
 */
public final class ShopifyAdapter implements MarketplaceAdapter {

    private static final String API_VERSION = "2025-01";
    private final HttpTransport http;

    public ShopifyAdapter() {
        this(new JdkHttpTransport());
    }

    public ShopifyAdapter(HttpTransport http) {
        this.http = Objects.requireNonNull(http);
    }

    @Override
    public MarketplaceId marketplaceId() {
        return MarketplaceId.SHOPIFY;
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
        return new RateLimitPolicy(2, 40, "Shopify Admin leaky bucket (2 req/s restore, 40 burst)");
    }

    private String apiBase(ChannelCredentials c) {
        String host = (c.baseUrl() != null && !c.baseUrl().isBlank())
                ? c.baseUrl().replaceAll("/+$", "")
                : "https://" + c.extra("shopDomain", "demo.myshopify.com");
        return host + "/admin/api/" + API_VERSION;
    }

    private Map<String, String> headers(ChannelCredentials c) {
        return Map.of(
                "X-Shopify-Access-Token", c.accessToken() == null ? "" : c.accessToken(),
                "Content-Type", "application/json",
                "Accept", "application/json"
        );
    }

    @Override
    public OAuthToken refreshToken(ChannelCredentials credentials) {
        // Shopify offline Admin tokens are permanent unless exchanging an authorization code
        if (credentials.accessToken() != null && !credentials.accessToken().isBlank()) {
            return new OAuthToken(credentials.accessToken(), null, "X-Shopify-Access-Token", null);
        }
        String url = apiBase(credentials).replace("/admin/api/" + API_VERSION, "/admin/oauth/access_token");
        String body = JsonSupport.toJson(Map.of(
                "client_id", credentials.apiKey(),
                "client_secret", credentials.apiSecret(),
                "code", credentials.extra("authCode", "")
        ));
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(url, Map.of("Content-Type", "application/json"), body)));
        var json = JsonSupport.parse(res.body());
        return new OAuthToken(json.path("access_token").asText(), null, "X-Shopify-Access-Token", null);
    }

    @Override
    public Listing upsertListing(ChannelCredentials credentials, Listing listing) {
        Map<String, Object> variant = Map.of(
                "sku", listing.sku(),
                "price", listing.price().amount().toPlainString(),
                "option1", listing.size() == null ? "Default" : listing.size(),
                "inventory_management", "shopify",
                "inventory_quantity", listing.quantity()
        );
        Map<String, Object> payload = Map.of("product", Map.of(
                "title", listing.title(),
                "body_html", listing.description() == null ? "" : listing.description(),
                "vendor", listing.brand() == null ? "" : listing.brand(),
                "product_type", listing.category() == null ? "" : listing.category(),
                "status", listing.status() == Listing.ListingStatus.ACTIVE ? "active" : "draft",
                "variants", List.of(variant)
        ));

        HttpTransport.HttpRequest req = listing.externalListingId() == null
                ? HttpTransport.HttpRequest.post(apiBase(credentials) + "/products.json", headers(credentials), JsonSupport.toJson(payload))
                : HttpTransport.HttpRequest.put(apiBase(credentials) + "/products/" + listing.externalListingId() + ".json", headers(credentials), JsonSupport.toJson(payload));

        var res = AdapterHttpHelper.checkResponse(marketplaceId(), http.send(req));
        var node = JsonSupport.parse(res.body()).path("product");
        String extId = node.path("id").asText(listing.externalListingId() != null ? listing.externalListingId() : "sh-" + listing.sku());
        return listing.withExternalId(extId, MarketplaceId.SHOPIFY, listing.status());
    }

    @Override
    public void delistListing(ChannelCredentials credentials, String externalListingId) {
        String url = apiBase(credentials) + "/products/" + externalListingId + ".json";
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.delete(url, headers(credentials))));
    }

    @Override
    public InventoryLevel syncInventory(ChannelCredentials credentials, String sku, int availableQuantity) {
        String locationId = credentials.extra("locationId", "default-location");
        String inventoryItemId = credentials.extra("inventoryItem:" + sku, sku);
        boolean useGraphQl = "graphql".equalsIgnoreCase(credentials.extra("apiMode", ""))
                || inventoryItemId.startsWith("gid://shopify/");

        if (useGraphQl) {
            String gqlLocation = locationId.startsWith("gid://") ? locationId : "gid://shopify/Location/" + locationId;
            String gqlItem = inventoryItemId.startsWith("gid://") ? inventoryItemId : "gid://shopify/InventoryItem/" + inventoryItemId;
            String mutation = """
                    mutation inventorySetQuantities($input: InventorySetQuantitiesInput!) {
                      inventorySetQuantities(input: $input) {
                        userErrors { field message }
                        inventoryAdjustmentGroup { reason }
                      }
                    }
                    """;
            String body = JsonSupport.toJson(Map.of(
                    "query", mutation,
                    "variables", Map.of("input", Map.of(
                            "name", "available",
                            "reason", "correction",
                            "ignoreCompareQuantity", true,
                            "quantities", List.of(Map.of(
                                    "inventoryItemId", gqlItem,
                                    "locationId", gqlLocation,
                                    "quantity", availableQuantity
                            ))
                    ))
            ));
            var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                    http.send(HttpTransport.HttpRequest.post(apiBase(credentials) + "/graphql.json", headers(credentials), body)));
            var userErrors = JsonSupport.parse(res.body()).path("data").path("inventorySetQuantities").path("userErrors");
            if (userErrors.isArray() && !userErrors.isEmpty()) {
                throw new dev.shelfmesh.core.spi.MarketplaceException.ListingRejectedException(
                        MarketplaceId.SHOPIFY, 422, "Shopify GraphQL userErrors: " + userErrors);
            }
            return new InventoryLevel(sku, MarketplaceId.SHOPIFY, availableQuantity, gqlLocation, Instant.now());
        }

        String body = JsonSupport.toJson(Map.of(
                "location_id", locationId,
                "inventory_item_id", inventoryItemId,
                "available", availableQuantity
        ));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(apiBase(credentials) + "/inventory_levels/set.json", headers(credentials), body)));
        return new InventoryLevel(sku, MarketplaceId.SHOPIFY, availableQuantity, locationId, Instant.now());
    }

    @Override
    public InventoryLevel fetchInventory(ChannelCredentials credentials, String sku) {
        String locationId = credentials.extra("locationId", "default-location");
        String inventoryItemId = credentials.extra("inventoryItem:" + sku, sku);
        String url = apiBase(credentials) + "/inventory_levels.json?inventory_item_ids=" + inventoryItemId + "&location_ids=" + locationId;
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(url, headers(credentials))));
        var levels = JsonSupport.parse(res.body()).path("inventory_levels");
        int qty = levels.isArray() && !levels.isEmpty() ? levels.get(0).path("available").asInt(0) : 0;
        return new InventoryLevel(sku, MarketplaceId.SHOPIFY, qty, locationId, Instant.now());
    }

    @Override
    public List<Order> fetchOrders(ChannelCredentials credentials, Instant since) {
        String url = apiBase(credentials) + "/orders.json?status=any&created_at_min=" + since;
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(url, headers(credentials))));
        var arr = JsonSupport.parse(res.body()).path("orders");
        List<Order> out = new ArrayList<>();
        if (arr.isArray()) {
            for (var n : arr) {
                out.add(mapOrder(n));
            }
        }
        return out;
    }

    @Override
    public void pushTracking(ChannelCredentials credentials, ShipmentTracking tracking) {
        String url = apiBase(credentials) + "/orders/" + tracking.externalOrderId() + "/fulfillments.json";
        String body = JsonSupport.toJson(Map.of("fulfillment", Map.of(
                "tracking_company", tracking.carrier(),
                "tracking_number", tracking.trackingNumber(),
                "tracking_url", tracking.trackingUrl() == null ? "" : tracking.trackingUrl(),
                "notify_customer", true
        )));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(url, headers(credentials), body)));
    }

    @Override
    public boolean verifyWebhook(ChannelCredentials credentials, byte[] rawBody, Map<String, String> headers) {
        String sig = HmacSigner.headerIgnoreCase(headers, "X-Shopify-Hmac-Sha256");
        return HmacSigner.verifyBase64(credentials.webhookSecret(), rawBody, sig);
    }

    @Override
    public WebhookEvent parseWebhook(byte[] rawBody, Map<String, String> headers) {
        String topic = Optional.ofNullable(HmacSigner.headerIgnoreCase(headers, "X-Shopify-Topic")).orElse("orders/create");
        String eventId = Optional.ofNullable(HmacSigner.headerIgnoreCase(headers, "X-Shopify-Webhook-Id")).orElse(UUID.randomUUID().toString());
        var root = JsonSupport.parse(rawBody);

        return switch (topic) {
            case "orders/create", "orders/paid" -> new WebhookEvent.OrderCreated(eventId, MarketplaceId.SHOPIFY, mapOrder(root), Instant.now());
            case "orders/cancelled" -> {
                var firstItem = root.path("line_items").isArray() && !root.path("line_items").isEmpty() ? root.path("line_items").get(0) : null;
                yield new WebhookEvent.OrderCancelled(
                        eventId, MarketplaceId.SHOPIFY, root.path("id").asText(),
                        firstItem != null ? firstItem.path("sku").asText() : null,
                        firstItem != null ? firstItem.path("quantity").asInt(1) : 0,
                        Instant.now()
                );
            }
            case "inventory_levels/update" -> new WebhookEvent.InventoryChanged(
                    eventId, MarketplaceId.SHOPIFY,
                    root.path("sku").asText(root.path("inventory_item_id").asText()),
                    root.path("available").asInt(0),
                    Instant.now()
            );
            default -> new WebhookEvent.UnknownEvent(eventId, MarketplaceId.SHOPIFY, topic, Map.of(), Instant.now());
        };
    }

    private Order mapOrder(com.fasterxml.jackson.databind.JsonNode n) {
        List<Order.OrderItem> items = new ArrayList<>();
        String currency = n.path("currency").asText("USD");
        if (n.path("line_items").isArray()) {
            for (var li : n.path("line_items")) {
                items.add(new Order.OrderItem(
                        li.path("sku").asText("UNKNOWN"),
                        li.path("id").asText(),
                        li.path("title").asText(),
                        li.path("quantity").asInt(1),
                        Money.of(li.path("price").asDouble(0.0), currency)
                ));
            }
        }
        String buyer = (n.path("customer").path("first_name").asText("") + " " + n.path("customer").path("last_name").asText("")).trim();
        return new Order(
                n.path("id").asText(),
                MarketplaceId.SHOPIFY,
                Order.OrderStatus.PAID,
                buyer.isEmpty() ? "Shopify Customer" : buyer,
                n.path("email").asText(""),
                n.path("shipping_address").path("address1").asText(""),
                Money.of(n.path("total_price").asDouble(0.0), currency),
                items,
                Instant.now(),
                Map.of("orderNumber", n.path("name").asText(""))
        );
    }
}
