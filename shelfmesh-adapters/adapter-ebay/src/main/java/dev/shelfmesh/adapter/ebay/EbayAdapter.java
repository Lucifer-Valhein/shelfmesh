package dev.shelfmesh.adapter.ebay;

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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/**
 * Clean-room eBay Sell API adapter (OAuth2 refresh, Inventory API, Offer API, Fulfillment API).
 */
public final class EbayAdapter implements MarketplaceAdapter {

    private static final String DEFAULT_BASE = "https://api.ebay.com";
    private final HttpTransport http;

    public EbayAdapter() {
        this(new JdkHttpTransport());
    }

    public EbayAdapter(HttpTransport http) {
        this.http = Objects.requireNonNull(http);
    }

    @Override
    public MarketplaceId marketplaceId() {
        return MarketplaceId.EBAY;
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
        return new RateLimitPolicy(5, 25, "eBay Sell API per-app quota");
    }

    private String base(ChannelCredentials c) {
        return (c.baseUrl() != null && !c.baseUrl().isBlank()) ? c.baseUrl().replaceAll("/+$", "") : DEFAULT_BASE;
    }

    private Map<String, String> authHeaders(ChannelCredentials c) {
        return Map.of(
                "Authorization", "Bearer " + (c.accessToken() == null ? "" : c.accessToken()),
                "Content-Type", "application/json",
                "Content-Language", c.extra("contentLanguage", "en-US"),
                "Accept", "application/json"
        );
    }

    @Override
    public OAuthToken refreshToken(ChannelCredentials credentials) {
        String basic = Base64.getEncoder().encodeToString(
                (credentials.apiKey() + ":" + credentials.apiSecret()).getBytes(StandardCharsets.UTF_8));
        String form = "grant_type=refresh_token&refresh_token=" +
                URLEncoder.encode(credentials.refreshToken() == null ? "" : credentials.refreshToken(), StandardCharsets.UTF_8);
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(
                        base(credentials) + "/identity/v1/oauth2/token",
                        Map.of("Authorization", "Basic " + basic, "Content-Type", "application/x-www-form-urlencoded"),
                        form
                )));
        var json = JsonSupport.parse(res.body());
        long expiresIn = json.path("expires_in").asLong(7200);
        return new OAuthToken(
                json.path("access_token").asText(),
                credentials.refreshToken(),
                json.path("token_type").asText("User Access Token"),
                Instant.now().plusSeconds(expiresIn)
        );
    }

    @Override
    public Listing upsertListing(ChannelCredentials credentials, Listing listing) {
        String skuEncoded = URLEncoder.encode(listing.sku(), StandardCharsets.UTF_8);
        String invBody = JsonSupport.toJson(Map.of(
                "availability", Map.of("shipToLocationAvailability", Map.of("quantity", listing.quantity())),
                "condition", "NEW".equalsIgnoreCase(listing.condition()) ? "NEW" : "USED_EXCELLENT",
                "product", Map.of(
                        "title", listing.title(),
                        "description", listing.description() == null ? listing.title() : listing.description(),
                        "brand", listing.brand() == null ? "Unbranded" : listing.brand(),
                        "imageUrls", listing.imageUrls()
                )
        ));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.put(base(credentials) + "/sell/inventory/v1/inventory_item/" + skuEncoded, authHeaders(credentials), invBody)));

        String offerBody = JsonSupport.toJson(Map.of(
                "sku", listing.sku(),
                "marketplaceId", credentials.extra("ebayMarketplaceId", "EBAY_US"),
                "format", "FIXED_PRICE",
                "availableQuantity", listing.quantity(),
                "pricingSummary", Map.of("price", Map.of("value", listing.price().amount().toPlainString(), "currency", listing.price().currency()))
        ));
        var offerRes = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/sell/inventory/v1/offer", authHeaders(credentials), offerBody)));
        String offerId = JsonSupport.parse(offerRes.body()).path("offerId").asText("ebay-offer-" + listing.sku());
        return listing.withExternalId(offerId, MarketplaceId.EBAY, listing.status());
    }

    @Override
    public void delistListing(ChannelCredentials credentials, String externalListingId) {
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(
                        base(credentials) + "/sell/inventory/v1/offer/" + externalListingId + "/withdraw",
                        authHeaders(credentials), "{}"
                )));
    }

    @Override
    public InventoryLevel syncInventory(ChannelCredentials credentials, String sku, int availableQuantity) {
        String body = JsonSupport.toJson(Map.of("requests", List.of(Map.of(
                "sku", sku,
                "shipToLocationAvailability", Map.of("quantity", availableQuantity)
        ))));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(
                        base(credentials) + "/sell/inventory/v1/bulk_update_price_quantity",
                        authHeaders(credentials), body
                )));
        return new InventoryLevel(sku, MarketplaceId.EBAY, availableQuantity, credentials.extra("merchantLocationKey", "default"), Instant.now());
    }

    @Override
    public InventoryLevel fetchInventory(ChannelCredentials credentials, String sku) {
        String skuEncoded = URLEncoder.encode(sku, StandardCharsets.UTF_8);
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(base(credentials) + "/sell/inventory/v1/inventory_item/" + skuEncoded, authHeaders(credentials))));
        int qty = JsonSupport.parse(res.body()).path("availability").path("shipToLocationAvailability").path("quantity").asInt(0);
        return new InventoryLevel(sku, MarketplaceId.EBAY, qty, credentials.extra("merchantLocationKey", "default"), Instant.now());
    }

    @Override
    public List<Order> fetchOrders(ChannelCredentials credentials, Instant since) {
        String url = base(credentials) + "/sell/fulfillment/v1/order?filter=creationdate:%5B" + since + "..%5D";
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(url, authHeaders(credentials))));
        List<Order> out = new ArrayList<>();
        var arr = JsonSupport.parse(res.body()).path("orders");
        if (arr.isArray()) {
            for (var n : arr) {
                out.add(mapOrder(n));
            }
        }
        return out;
    }

    @Override
    public void pushTracking(ChannelCredentials credentials, ShipmentTracking tracking) {
        String url = base(credentials) + "/sell/fulfillment/v1/order/" + tracking.externalOrderId() + "/shipping_fulfillment";
        String body = JsonSupport.toJson(Map.of(
                "shippingCarrierCode", tracking.carrier(),
                "trackingNumber", tracking.trackingNumber()
        ));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.post(url, authHeaders(credentials), body)));
    }

    @Override
    public boolean verifyWebhook(ChannelCredentials credentials, byte[] rawBody, Map<String, String> headers) {
        String sig = HmacSigner.headerIgnoreCase(headers, "X-EBAY-SIGNATURE");
        return HmacSigner.verifyBase64(credentials.webhookSecret(), rawBody, sig);
    }

    @Override
    public WebhookEvent parseWebhook(byte[] rawBody, Map<String, String> headers) {
        var root = JsonSupport.parse(rawBody);
        String eventId = root.path("notification").path("notificationId").asText(UUID.randomUUID().toString());
        String topic = root.path("metadata").path("topic").asText("ORDER_CONFIRMATION");
        var data = root.path("notification").path("data");
        if (topic.contains("ORDER")) {
            return new WebhookEvent.OrderCreated(eventId, MarketplaceId.EBAY, mapOrder(data), Instant.now());
        }
        return new WebhookEvent.UnknownEvent(eventId, MarketplaceId.EBAY, topic, Map.of(), Instant.now());
    }

    private Order mapOrder(com.fasterxml.jackson.databind.JsonNode n) {
        String currency = n.path("pricingSummary").path("total").path("currency").asText("USD");
        double total = n.path("pricingSummary").path("total").path("value").asDouble(0.0);
        List<Order.OrderItem> items = new ArrayList<>();
        if (n.path("lineItems").isArray()) {
            for (var li : n.path("lineItems")) {
                items.add(new Order.OrderItem(
                        li.path("sku").asText("UNKNOWN"),
                        li.path("lineItemId").asText(),
                        li.path("title").asText(),
                        li.path("quantity").asInt(1),
                        Money.of(li.path("lineItemCost").path("value").asDouble(total), currency)
                ));
            }
        }
        return new Order(
                n.path("orderId").asText(),
                MarketplaceId.EBAY,
                Order.OrderStatus.PAID,
                n.path("buyer").path("username").asText("ebay-buyer"),
                "", "",
                Money.of(total, currency),
                items,
                Instant.now(),
                Map.of()
        );
    }
}
