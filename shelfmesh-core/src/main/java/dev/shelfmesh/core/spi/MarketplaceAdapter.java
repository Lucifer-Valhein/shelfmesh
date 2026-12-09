package dev.shelfmesh.core.spi;

import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.ChannelModels.InventoryLevel;
import dev.shelfmesh.core.model.ChannelModels.OAuthToken;
import dev.shelfmesh.core.model.ChannelModels.RateLimitPolicy;
import dev.shelfmesh.core.model.ChannelModels.ShipmentTracking;
import dev.shelfmesh.core.model.Listing;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.model.Order;
import dev.shelfmesh.core.model.WebhookEvent;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Frozen v1 Marketplace Adapter SPI.
 * Pure Java 25 interface with zero framework dependencies — usable in Quarkus, Spring Boot, Micronaut, or plain Java.
 */
public interface MarketplaceAdapter {

    MarketplaceId marketplaceId();

    Set<AdapterCapability> capabilities();

    RateLimitPolicy rateLimitPolicy();

    /**
     * Exchanges or refreshes OAuth credentials for an active bearer/access token.
     */
    OAuthToken refreshToken(ChannelCredentials credentials);

    /**
     * Creates or updates a product listing on the target marketplace.
     */
    Listing upsertListing(ChannelCredentials credentials, Listing listing);

    /**
     * Delists/ends an active listing on the target marketplace.
     */
    void delistListing(ChannelCredentials credentials, String externalListingId);

    /**
     * Pushes the authoritative available quantity for a SKU to the marketplace.
     */
    InventoryLevel syncInventory(ChannelCredentials credentials, String sku, int availableQuantity);

    /**
     * Fetches the current inventory quantity reported by the marketplace for drift reconciliation.
     */
    InventoryLevel fetchInventory(ChannelCredentials credentials, String sku);

    /**
     * Fetches orders created/updated since {@code since}.
     */
    List<Order> fetchOrders(ChannelCredentials credentials, Instant since);

    /**
     * Pushes shipment tracking / fulfillment status back to the marketplace.
     */
    void pushTracking(ChannelCredentials credentials, ShipmentTracking tracking);

    /**
     * Cryptographically verifies the authenticity of an inbound webhook payload.
     */
    boolean verifyWebhook(ChannelCredentials credentials, byte[] rawBody, Map<String, String> headers);

    /**
     * Parses and normalizes a verified marketplace webhook payload into a canonical {@link WebhookEvent}.
     */
    WebhookEvent parseWebhook(byte[] rawBody, Map<String, String> headers);

    enum AdapterCapability {
        OAUTH_REFRESH,
        LISTINGS_CRUD,
        INVENTORY_SYNC,
        ORDER_SYNC,
        FULFILLMENT_TRACKING,
        WEBHOOKS,
        BID_ASK_MARKET
    }
}
