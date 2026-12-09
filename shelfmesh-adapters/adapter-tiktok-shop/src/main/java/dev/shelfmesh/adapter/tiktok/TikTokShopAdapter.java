package dev.shelfmesh.adapter.tiktok;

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
 * Clean-room TikTok Shop Open API v2 (202309) adapter.
 * Implements TikTok's canonical HMAC-SHA256 request signing (app_secret + path + sorted_params + body + app_secret),
 * x-tts-access-token auth, Product/Inventory/Order/Fulfillment endpoints, and webhook verification.
 */
public final class TikTokShopAdapter implements MarketplaceAdapter {

    private static final String DEFAULT_BASE = "https://open-api.tiktokglobalshop.com";
    private final HttpTransport http;

    public TikTokShopAdapter() {
        this(new JdkHttpTransport());
    }

    public TikTokShopAdapter(HttpTransport http) {
        this.http = Objects.requireNonNull(http);
    }

    @Override
    public MarketplaceId marketplaceId() {
        return MarketplaceId.TIKTOK_SHOP;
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
        return new RateLimitPolicy(20, 50, "TikTok Shop Open API v2 signed quota");
    }

    private String base(ChannelCredentials c) {
        return (c.baseUrl() != null && !c.baseUrl().isBlank()) ? c.baseUrl().replaceAll("/+$", "") : DEFAULT_BASE;
    }

    /**
     * TikTok Shop v2 canonical HMAC-SHA256 signature:
     * HMAC_SHA256(appSecret, appSecret + path + sortedKeyValues + rawBody + appSecret).
     */
    public static String signRequest(String appSecret, String path, Map<String, String> queryParams, String body) {
        TreeMap<String, String> sorted = new TreeMap<>(queryParams);
        StringBuilder sb = new StringBuilder();
        String sec = appSecret == null ? "" : appSecret;
        sb.append(sec).append(path);
        for (var e : sorted.entrySet()) {
            if (!"sign".equals(e.getKey()) && !"access_token".equals(e.getKey())) {
                sb.append(e.getKey()).append(e.getValue());
            }
        }
        if (body != null && !body.isEmpty()) {
            sb.append(body);
        }
        sb.append(sec);
        return HmacSigner.hmacSha256Hex(sec, sb.toString());
    }

    private String signedUrl(ChannelCredentials c, String path, Map<String, String> extraParams, String body) {
        Map<String, String> params = new LinkedHashMap<>(extraParams);
        params.put("app_key", c.apiKey() == null ? "" : c.apiKey());
        params.put("timestamp", String.valueOf(Instant.now().getEpochSecond()));
        if (c.extra("shopCipher", null) != null) {
            params.put("shop_cipher", c.extra("shopCipher", ""));
        }
        String sig = signRequest(c.apiSecret(), path, params, body);
        params.put("sign", sig);
        StringBuilder q = new StringBuilder();
        for (var e : params.entrySet()) {
            if (!q.isEmpty()) q.append("&");
            q.append(e.getKey()).append("=").append(e.getValue());
        }
        return base(c) + path + "?" + q;
    }

    private Map<String, String> headers(ChannelCredentials c) {
        return Map.of(
                "x-tts-access-token", c.accessToken() == null ? "" : c.accessToken(),
                "Content-Type", "application/json",
                "Accept", "application/json"
        );
    }

    @Override
    public OAuthToken refreshToken(ChannelCredentials credentials) {
        String authBase = credentials.extra("authBaseUrl", "https://auth.tiktok-shops.com");
        String url = authBase + "/api/v2/token/refresh?app_key=" + credentials.apiKey()
                + "&app_secret=" + credentials.apiSecret()
                + "&refresh_token=" + credentials.refreshToken()
                + "&grant_type=refresh_token";
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(url, Map.of("Accept", "application/json"))));
        var data = JsonSupport.parse(res.body()).path("data");
        return new OAuthToken(
                data.path("access_token").asText(),
                data.path("refresh_token").asText(credentials.refreshToken()),
                "x-tts-access-token",
                Instant.now().plusSeconds(data.path("access_token_expire_in").asLong(86400))
        );
    }

    @Override
    public Listing upsertListing(ChannelCredentials credentials, Listing listing) {
        String path = listing.externalListingId() == null
                ? "/product/202309/products"
                : "/product/202309/products/" + listing.externalListingId();
        String body = JsonSupport.toJson(Map.of(
                "title", listing.title(),
                "description", listing.description() == null ? listing.title() : listing.description(),
                "skus", List.of(Map.of(
                        "seller_sku", listing.sku(),
                        "price", Map.of("amount", listing.price().amount().toPlainString(), "currency", listing.price().currency()),
                        "inventory", List.of(Map.of("warehouse_id", credentials.extra("warehouseId", "wh-1"), "quantity", listing.quantity()))
                ))
        ));
        String url = signedUrl(credentials, path, Map.of(), body);
        var req = listing.externalListingId() == null
                ? HttpTransport.HttpRequest.post(url, headers(credentials), body)
                : HttpTransport.HttpRequest.put(url, headers(credentials), body);
        var res = AdapterHttpHelper.checkResponse(marketplaceId(), http.send(req));
        String productId = JsonSupport.parse(res.body()).path("data").path("product_id").asText("tts-" + listing.sku());
        return listing.withExternalId(productId, MarketplaceId.TIKTOK_SHOP, listing.status());
    }

    @Override
    public void delistListing(ChannelCredentials credentials, String externalListingId) {
        String path = "/product/202309/products/deactivate";
        String body = JsonSupport.toJson(Map.of("product_ids", List.of(externalListingId)));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(signedUrl(credentials, path, Map.of(), body), headers(credentials), body)));
    }

    @Override
    public InventoryLevel syncInventory(ChannelCredentials credentials, String sku, int availableQuantity) {
        String productId = credentials.extra("product:" + sku, sku);
        String warehouseId = credentials.extra("warehouseId", "wh-1");
        String path = "/product/202309/products/" + productId + "/inventory/update";
        String body = JsonSupport.toJson(Map.of("skus", List.of(Map.of(
                "seller_sku", sku,
                "inventory", List.of(Map.of("warehouse_id", warehouseId, "quantity", availableQuantity))
        ))));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(signedUrl(credentials, path, Map.of(), body), headers(credentials), body)));
        return new InventoryLevel(sku, MarketplaceId.TIKTOK_SHOP, availableQuantity, warehouseId, Instant.now());
    }

    @Override
    public InventoryLevel fetchInventory(ChannelCredentials credentials, String sku) {
        String path = "/product/202309/inventory/search";
        String body = JsonSupport.toJson(Map.of("sku_ids", List.of(sku)));
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(signedUrl(credentials, path, Map.of(), body), headers(credentials), body)));
        var arr = JsonSupport.parse(res.body()).path("data").path("inventory");
        int qty = arr.isArray() && !arr.isEmpty() ? arr.get(0).path("quantity").asInt(0) : 0;
        return new InventoryLevel(sku, MarketplaceId.TIKTOK_SHOP, qty, credentials.extra("warehouseId", "wh-1"), Instant.now());
    }

    @Override
    public List<Order> fetchOrders(ChannelCredentials credentials, Instant since) {
        String path = "/order/202309/orders/search";
        String body = JsonSupport.toJson(Map.of("create_time_ge", since.getEpochSecond()));
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(signedUrl(credentials, path, Map.of(), body), headers(credentials), body)));
        var arr = JsonSupport.parse(res.body()).path("data").path("orders");
        List<Order> out = new ArrayList<>();
        if (arr.isArray()) {
            for (var n : arr) out.add(mapOrder(n));
        }
        return out;
    }

    @Override
    public void pushTracking(ChannelCredentials credentials, ShipmentTracking tracking) {
        String path = "/fulfillment/202309/orders/" + tracking.externalOrderId() + "/shipping_info/update";
        String body = JsonSupport.toJson(Map.of(
                "tracking_number", tracking.trackingNumber(),
                "shipping_provider_id", tracking.carrier()
        ));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(signedUrl(credentials, path, Map.of(), body), headers(credentials), body)));
    }

    @Override
    public boolean verifyWebhook(ChannelCredentials credentials, byte[] rawBody, Map<String, String> headers) {
        String sig = HmacSigner.headerIgnoreCase(headers, "X-TikTok-Signature");
        return HmacSigner.verifyHex(credentials.webhookSecret(), rawBody, sig);
    }

    @Override
    public WebhookEvent parseWebhook(byte[] rawBody, Map<String, String> headers) {
        var root = JsonSupport.parse(rawBody);
        String eventId = root.path("tts_notification_id").asText(UUID.randomUUID().toString());
        int typeCode = root.path("type").asInt(1);
        if (typeCode == 1 || "ORDER_STATUS_CHANGE".equalsIgnoreCase(root.path("event_type").asText())) {
            return new WebhookEvent.OrderCreated(eventId, MarketplaceId.TIKTOK_SHOP, mapOrder(root.path("data")), Instant.now());
        }
        return new WebhookEvent.UnknownEvent(eventId, MarketplaceId.TIKTOK_SHOP, String.valueOf(typeCode), Map.of(), Instant.now());
    }

    private Order mapOrder(com.fasterxml.jackson.databind.JsonNode n) {
        String currency = n.path("payment").path("currency").asText("USD");
        double total = n.path("payment").path("total_amount").asDouble(0.0);
        List<Order.OrderItem> items = new ArrayList<>();
        if (n.path("line_items").isArray()) {
            for (var li : n.path("line_items")) {
                items.add(new Order.OrderItem(
                        li.path("seller_sku").asText("UNKNOWN"),
                        li.path("id").asText(),
                        li.path("product_name").asText(),
                        li.path("quantity").asInt(1),
                        Money.of(li.path("sale_price").asDouble(total), currency)
                ));
            }
        }
        return new Order(
                n.path("id").asText(n.path("order_id").asText()),
                MarketplaceId.TIKTOK_SHOP,
                Order.OrderStatus.AWAITING_SHIPMENT,
                n.path("recipient_address").path("name").asText("TikTok Buyer"),
                "",
                n.path("recipient_address").path("full_address").asText(""),
                Money.of(total, currency),
                items,
                Instant.now(),
                Map.of()
        );
    }
}
