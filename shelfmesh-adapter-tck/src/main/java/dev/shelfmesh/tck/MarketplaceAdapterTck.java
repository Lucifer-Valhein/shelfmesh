package dev.shelfmesh.tck;

import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.ChannelModels.InventoryLevel;
import dev.shelfmesh.core.model.ChannelModels.OAuthToken;
import dev.shelfmesh.core.model.ChannelModels.ShipmentTracking;
import dev.shelfmesh.core.model.Listing;
import dev.shelfmesh.core.model.Money;
import dev.shelfmesh.core.model.Order;
import dev.shelfmesh.core.model.WebhookEvent;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Official ShelfMesh JUnit 5 Adapter Conformance Test Kit (TCK).
 * Extend this class in any official or community marketplace adapter to prove v1 SPI compliance.
 */
public abstract class MarketplaceAdapterTck {

    protected abstract MarketplaceAdapter createAdapter();

    protected abstract ChannelCredentials sampleCredentials();

    protected abstract SignedWebhookFixture sampleOrderWebhook(ChannelCredentials credentials);

    public record SignedWebhookFixture(byte[] rawBody, Map<String, String> headers, String expectedOrderId, String expectedSku) {}

    protected Listing sampleListing() {
        return new Listing(
                "AJ1-LOST-FOUND-10",
                null,
                null,
                "Air Jordan 1 Retro High OG Lost & Found",
                "Brand new deadstock with original box",
                "Nike",
                "Sneakers",
                "10",
                "NEW",
                "00196154512345",
                Money.usd(425.00),
                3,
                Listing.ListingStatus.ACTIVE,
                List.of("https://cdn.example.com/aj1.jpg"),
                Map.of("colorway", "Varsity Red/Black-Sail"),
                Instant.now()
        );
    }

    @Test
    void declaresValidMarketplaceIdCapabilitiesAndRateLimit() {
        var adapter = createAdapter();
        assertNotNull(adapter.marketplaceId());
        assertNotNull(adapter.capabilities());
        assertFalse(adapter.capabilities().isEmpty());
        assertNotNull(adapter.rateLimitPolicy());
        assertTrue(adapter.rateLimitPolicy().requestsPerSecond() > 0);
    }

    @Test
    void refreshesOAuthOrApiTokenCleanly() {
        var adapter = createAdapter();
        OAuthToken token = adapter.refreshToken(sampleCredentials());
        assertNotNull(token);
        assertNotNull(token.accessToken());
        assertFalse(token.accessToken().isBlank());
    }

    @Test
    void upsertsAndDelistsListing() {
        var adapter = createAdapter();
        var creds = sampleCredentials();
        Listing created = adapter.upsertListing(creds, sampleListing());
        assertNotNull(created);
        assertEquals(adapter.marketplaceId(), created.marketplace());
        assertNotNull(created.externalListingId());
        assertFalse(created.externalListingId().isBlank());
        assertDoesNotThrow(() -> adapter.delistListing(creds, created.externalListingId()));
    }

    @Test
    void syncsAndFetchesInventoryLevel() {
        var adapter = createAdapter();
        var creds = sampleCredentials();
        InventoryLevel synced = adapter.syncInventory(creds, "AJ1-LOST-FOUND-10", 4);
        assertNotNull(synced);
        assertEquals("AJ1-LOST-FOUND-10", synced.sku());
        assertEquals(4, synced.quantity());
        assertEquals(adapter.marketplaceId(), synced.marketplace());

        InventoryLevel fetched = adapter.fetchInventory(creds, "AJ1-LOST-FOUND-10");
        assertNotNull(fetched);
        assertEquals("AJ1-LOST-FOUND-10", fetched.sku());
        assertTrue(fetched.quantity() >= 0);
    }

    @Test
    void fetchesOrdersAndPushesTracking() {
        var adapter = createAdapter();
        var creds = sampleCredentials();
        List<Order> orders = adapter.fetchOrders(creds, Instant.now().minusSeconds(3600));
        assertNotNull(orders);
        assertFalse(orders.isEmpty(), "Adapter TCK expects at least one order from fixture transport");
        assertEquals(adapter.marketplaceId(), orders.getFirst().marketplace());

        assertDoesNotThrow(() -> adapter.pushTracking(
                creds,
                new ShipmentTracking(orders.getFirst().externalOrderId(), "UPS", "1Z999AA10123456784", "https://ups.com/track")
        ));
    }

    @Test
    void verifiesAuthenticWebhookAndRejectsTamperedPayload() {
        var adapter = createAdapter();
        var creds = sampleCredentials();
        var fixture = sampleOrderWebhook(creds);

        assertTrue(adapter.verifyWebhook(creds, fixture.rawBody(), fixture.headers()),
                "Authentic signed webhook must verify true");

        byte[] tampered = (new String(fixture.rawBody()) + " ").getBytes();
        assertFalse(adapter.verifyWebhook(creds, tampered, fixture.headers()),
                "Tampered webhook body must be rejected");
        assertFalse(adapter.verifyWebhook(creds, fixture.rawBody(), Map.of()),
                "Missing webhook signature headers must be rejected");
    }

    @Test
    void parsesOrderWebhookIntoCanonicalOrderCreatedEvent() {
        var adapter = createAdapter();
        var creds = sampleCredentials();
        var fixture = sampleOrderWebhook(creds);

        WebhookEvent event = adapter.parseWebhook(fixture.rawBody(), fixture.headers());
        assertNotNull(event);
        assertEquals(adapter.marketplaceId(), event.marketplace());
        assertInstanceOf(WebhookEvent.OrderCreated.class, event);

        var oc = (WebhookEvent.OrderCreated) event;
        assertEquals(fixture.expectedOrderId(), oc.order().externalOrderId());
        assertFalse(oc.order().items().isEmpty());
        assertEquals(fixture.expectedSku(), oc.order().items().getFirst().sku());
    }
}
