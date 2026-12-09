package dev.shelfmesh.adapter.whatnot;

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
 * Clean-room Whatnot Seller API adapter (Buy-It-Now &amp; live-show marketplace listings,
 * inventory sync, order/tracking management, and X-Whatnot-Signature HMAC-SHA256 webhooks).
 */
public final class WhatnotAdapter implements MarketplaceAdapter {

    private static final String DEFAULT_BASE = "https://api.whatnot.com/seller-api/v1";
    private final HttpTransport http;

    public WhatnotAdapter() {
        this(new JdkHttpTransport());
    }

    public WhatnotAdapter(HttpTransport http) {
        this.http = Objects.requireNonNull(http);
    }

    @Override
    public MarketplaceId marketplaceId() {
        return MarketplaceId.WHATNOT;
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
        return new RateLimitPolicy(5, 20, "Whatnot Seller API quota");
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
                "sku", listing.sku(),
                "title", listing.title(),
                "description", listing.description() == null ? listing.title() : listing.description(),
                "price_cents", listing.price().toMinorUnits(),
                "currency", listing.price().currency(),
                "quantity", listing.quantity(),
                "type", "BUY_IT_NOW",
                "status", listing.status() == Listing.ListingStatus.ACTIVE ? "ACTIVE" : "DRAFT"
        );
        var req = listing.externalListingId() == null
                ? HttpTransport.HttpRequest.post(base(credentials) + "/listings", headers(credentials), JsonSupport.toJson(payload))
                : HttpTransport.HttpRequest.patch(base(credentials) + "/listings/" + listing.externalListingId(), headers(credentials), JsonSupport.toJson(payload));
        var res = AdapterHttpHelper.checkResponse(marketplaceId(), http.send(req));
        String extId = JsonSupport.parse(res.body()).path("id").asText("wn-" + listing.sku());
        return listing.withExternalId(extId, MarketplaceId.WHATNOT, listing.status());
    }

    @Override
    public void delistListing(ChannelCredentials credentials, String externalListingId) {
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.delete(base(credentials) + "/listings/" + externalListingId, headers(credentials))));
    }

    @Override
    public InventoryLevel syncInventory(ChannelCredentials credentials, String sku, int availableQuantity) {
        String listingId = credentials.extra("listing:" + sku, sku);
        String body = JsonSupport.toJson(Map.of("sku", sku, "quantity", availableQuantity));
        AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.put(base(credentials) + "/listings/" + listingId + "/inventory", headers(credentials), body)));
        return new InventoryLevel(sku, MarketplaceId.WHATNOT, availableQuantity, "whatnot-store", Instant.now());
    }

    @Override
    public InventoryLevel fetchInventory(ChannelCredentials credentials, String sku) {
        String listingId = credentials.extra("listing:" + sku, sku);
        var res = AdapterHttpHelper.checkResponse(marketplaceId(),
                http.send(HttpTransport.HttpRequest.get(base(credentials) + "/listings/" + listingId + "/inventory", headers(credentials))));
        int qty = JsonSupport.parse(res.body()).path("quantity").asInt(0);
        return new InventoryLevel(sku, MarketplaceId.WHATNOT, qty, "whatnot-store", Instant.now());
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
                http.send(HttpTransport.HttpRequest.post(base(credentials) + "/orders/" + tracking.externalOrderId() + "/tracking", headers(credentials), body)));
    }

    @Override
    public boolean verifyWebhook(ChannelCredentials credentials, byte[] rawBody, Map<String, String> headers) {
        String sig = HmacSigner.headerIgnoreCase(headers, "X-Whatnot-Signature");
        return HmacSigner.verifyHex(credentials.webhookSecret(), rawBody, sig);
    }

    @Override
    public WebhookEvent parseWebhook(byte[] rawBody, Map<String, String> headers) {
        var root = JsonSupport.parse(rawBody);
        String eventId = root.path("event_id").asText(UUID.randomUUID().toString());
        String type = root.path("event_type").asText("order.created");
        if (type.contains("order.created") || type.contains("order.paid")) {
            return new WebhookEvent.OrderCreated(eventId, MarketplaceId.WHATNOT, mapOrder(root.path("order")), Instant.now());
        }
        if (type.contains("cancel")) {
            var o = root.path("order");
            return new WebhookEvent.OrderCancelled(eventId, MarketplaceId.WHATNOT, o.path("id").asText(), o.path("sku").asText(), o.path("quantity").asInt(1), Instant.now());
        }
        return new WebhookEvent.UnknownEvent(eventId, MarketplaceId.WHATNOT, type, Map.of(), Instant.now());
    }

    private Order mapOrder(com.fasterxml.jackson.databind.JsonNode n) {
        String currency = n.path("currency").asText("USD");
        double total = n.path("total_cents").asLong(0) / 100.0;
        String sku = n.path("sku").asText("UNKNOWN");
        int qty = n.path("quantity").asInt(1);
        return new Order(
                n.path("id").asText(),
                MarketplaceId.WHATNOT,
                Order.OrderStatus.PAID,
                n.path("buyer_username").asText("whatnot-buyer"),
                "", "",
                Money.of(total, currency),
                List.of(new Order.OrderItem(sku, n.path("listing_id").asText("wn-1"), n.path("title").asText(sku), qty, Money.of(total / Math.max(1, qty), currency))),
                Instant.now(),
                Map.of()
        );
    }
}
