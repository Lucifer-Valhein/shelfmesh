package dev.shelfmesh.adapter.poizon;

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
 * Clean-room Poizon (Dewu) International Seller Open API adapter.
 * Implements AppKey + sorted-parameter HMAC-SHA256 request signing, normal bidding/listings,
 * inventory sync, order/tracking sync, and webhook verification.
 */
public final class PoizonAdapter implements MarketplaceAdapter {

    private static final String DEFAULT_BASE = "https://open.poizon.com";
    private final HttpTransport http;

    public PoizonAdapter() {
        this(new JdkHttpTransport());
    }

    public PoizonAdapter(HttpTransport http) {
        this.http = Objects.requireNonNull(http);
    }

    @Override
    public MarketplaceId marketplaceId() {
        return MarketplaceId.POIZON;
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
        return new RateLimitPolicy(5, 15, "Poizon Open API signed QPS quota");
    }

    private String base(ChannelCredentials c) {
        return (c.baseUrl() != null && !c.baseUrl().isBlank()) ? c.baseUrl().replaceAll("/+$", "") : DEFAULT_BASE;
    }

    /**
     * Computes Poizon Open API deterministic sorted-parameter HMAC-SHA256 signature.
     */
    public static String signRequest(String appSecret, Map<String, Object> params) {
        TreeMap<String, Object> sorted = new TreeMap<>(params);
        StringBuilder sb = new StringBuilder();
        for (var e : sorted.entrySet()) {
            if (e.getValue() != null && !"sign".equals(e.getKey())) {
                sb.append(e.getKey()).append("=").append(e.getValue()).append("&");
            }
        }
        return HmacSigner.hmacSha256Hex(appSecret == null ? "" : appSecret, sb.toString());
    }

    private Map<String, String> signedHeaders(ChannelCredentials c, Map<String, Object> bodyMap) {
        String ts = String.valueOf(Instant.now().toEpochMilli());
        Map<String, Object> signPayload = new HashMap<>(bodyMap);
        signPayload.put("app_key", c.apiKey() == null ? "" : c.apiKey());
        signPayload.put("timestamp", ts);
        String signature = signRequest(c.apiSecret(), signPayload);
        return Map.of(
                "Content-Type", "application/json",
                "app_key", c.apiKey() == null ? "" : c.apiKey(),
                "access_token", c.accessToken() == null ? "" : c.accessToken(),
                "timestamp", ts,
                "sign", signature
        );
    }

    @Override
    public OAuthToken refreshToken(ChannelCredentials credentials) {
        Map<String, Object> payload = Map.of(
                "app_key", credentials.apiKey() == null ? "" : credentials.apiKey(),
                "refresh_token", credentials.refreshToken() == null ? "" : credentials.refreshToken()
        );
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/dop/api/v1/oauth/token/refresh", signedHeaders(credentials, payload), JsonSupport.toJson(payload))));
        var data = JsonSupport.parse(res.body()).path("data");
        return new OAuthToken(
                data.path("access_token").asText(credentials.accessToken()),
                data.path("refresh_token").asText(credentials.refreshToken()),
                "Bearer",
                Instant.now().plusSeconds(data.path("expires_in").asLong(7200))
        );
    }

    @Override
    public Listing upsertListing(ChannelCredentials credentials, Listing listing) {
        Map<String, Object> payload = Map.of(
                "merchant_sku_code", listing.sku(),
                "price", listing.price().amount().toPlainString(),
                "currency", listing.price().currency(),
                "qty", listing.quantity(),
                "size", listing.size() == null ? "44" : listing.size()
        );
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/dop/api/v1/pop/api/v1/intl-bidding/normal-bidding",
                        signedHeaders(credentials, payload), JsonSupport.toJson(payload))));
        String biddingNo = JsonSupport.parse(res.body()).path("data").path("bidding_no").asText("pz-" + listing.sku());
        return listing.withExternalId(biddingNo, MarketplaceId.POIZON, listing.status());
    }

    @Override
    public void delistListing(ChannelCredentials credentials, String externalListingId) {
        Map<String, Object> payload = Map.of("bidding_no", externalListingId);
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/dop/api/v1/pop/api/v1/intl-bidding/cancel",
                        signedHeaders(credentials, payload), JsonSupport.toJson(payload))));
    }

    @Override
    public InventoryLevel syncInventory(ChannelCredentials credentials, String sku, int availableQuantity) {
        Map<String, Object> payload = Map.of("merchant_sku_code", sku, "qty", availableQuantity);
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/dop/api/v1/pop/api/v1/intl-bidding/update-qty",
                        signedHeaders(credentials, payload), JsonSupport.toJson(payload))));
        return new InventoryLevel(sku, MarketplaceId.POIZON, availableQuantity, "poizon-intl", Instant.now());
    }

    @Override
    public InventoryLevel fetchInventory(ChannelCredentials credentials, String sku) {
        Map<String, Object> payload = Map.of("merchant_sku_code", sku);
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/dop/api/v1/pop/api/v1/intl-bidding/query",
                        signedHeaders(credentials, payload), JsonSupport.toJson(payload))));
        int qty = JsonSupport.parse(res.body()).path("data").path("qty").asInt(0);
        return new InventoryLevel(sku, MarketplaceId.POIZON, qty, "poizon-intl", Instant.now());
    }

    @Override
    public List<Order> fetchOrders(ChannelCredentials credentials, Instant since) {
        Map<String, Object> payload = Map.of("start_time", since.toEpochMilli());
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/dop/api/v1/pop/api/v1/intl-order/list",
                        signedHeaders(credentials, payload), JsonSupport.toJson(payload))));
        var arr = JsonSupport.parse(res.body()).path("data").path("list");
        List<Order> out = new ArrayList<>();
        if (arr.isArray()) {
            for (var n : arr) out.add(mapOrder(n));
        }
        return out;
    }

    @Override
    public void pushTracking(ChannelCredentials credentials, ShipmentTracking tracking) {
        Map<String, Object> payload = Map.of(
                "order_no", tracking.externalOrderId(),
                "express_company", tracking.carrier(),
                "express_no", tracking.trackingNumber()
        );
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/dop/api/v1/pop/api/v1/intl-order/ship",
                        signedHeaders(credentials, payload), JsonSupport.toJson(payload))));
    }

    @Override
    public boolean verifyWebhook(ChannelCredentials credentials, byte[] rawBody, Map<String, String> headers) {
        String sig = HmacSigner.headerIgnoreCase(headers, "X-Poizon-Signature");
        return HmacSigner.verifyHex(credentials.webhookSecret(), rawBody, sig);
    }

    @Override
    public WebhookEvent parseWebhook(byte[] rawBody, Map<String, String> headers) {
        var root = JsonSupport.parse(rawBody);
        String eventId = root.path("msg_id").asText(UUID.randomUUID().toString());
        String type = root.path("event_type").asText("ORDER_CREATED");
        if (type.contains("ORDER")) {
            return new WebhookEvent.OrderCreated(eventId, MarketplaceId.POIZON, mapOrder(root.path("data")), Instant.now());
        }
        return new WebhookEvent.UnknownEvent(eventId, MarketplaceId.POIZON, type, Map.of(), Instant.now());
    }

    private Order mapOrder(com.fasterxml.jackson.databind.JsonNode n) {
        String currency = n.path("currency").asText("USD");
        double price = n.path("price").asDouble(0.0);
        String sku = n.path("merchant_sku_code").asText("UNKNOWN");
        int qty = n.path("qty").asInt(1);
        return new Order(
                n.path("order_no").asText(),
                MarketplaceId.POIZON,
                Order.OrderStatus.AWAITING_SHIPMENT,
                "Poizon Inspection Center",
                "", "",
                Money.of(price * qty, currency),
                List.of(new Order.OrderItem(sku, n.path("bidding_no").asText("pz-item"), n.path("title").asText(sku), qty, Money.of(price, currency))),
                Instant.now(),
                Map.of()
        );
    }
}
