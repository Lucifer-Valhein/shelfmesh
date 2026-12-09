package dev.shelfmesh.store.jdbc;

import dev.shelfmesh.core.ledger.InventoryLedger;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.security.CredentialCipher;
import dev.shelfmesh.core.storage.StorageSpi.OutboxStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the zero-Hibernate JDBC store in both PostgreSQL and MySQL compatibility modes.
 */
class JdbcShelfMeshStoreTest {

    private JdbcDataSource newDataSource(String mode) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:sm_" + mode + "_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=" + mode + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @ParameterizedTest
    @ValueSource(strings = {"PostgreSQL", "MySQL"})
    void enforcesAtomicRowLockedAntiOversellAndEncryptedTokenVault(String mode) throws Exception {
        var ds = newDataSource(mode);
        var cipher = new CredentialCipher("shelfmesh-master-encryption-key-2026");
        var store = new JdbcShelfMeshStore(ds, cipher);
        store.initializeSchema();

        // 1. Stock-in qty=1 and race 25 Virtual Threads for concurrent sales
        store.stockIn("t1", "DUNK-PANDA-10", 1, "init-1", "PO-1");

        AtomicInteger ok = new AtomicInteger();
        AtomicInteger blocked = new AtomicInteger();
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 25; i++) {
                int idx = i;
                futures.add(exec.submit(() -> {
                    try {
                        store.commitSale("t1", "DUNK-PANDA-10", 1, MarketplaceId.SHOPIFY, "sale-" + idx, "SH-" + idx);
                        ok.incrementAndGet();
                    } catch (InventoryLedger.OversellException ex) {
                        blocked.incrementAndGet();
                    }
                }));
            }
            for (var f : futures) f.get();
        }
        assertEquals(1, ok.get(), "Exactly one SQL transaction must win FOR UPDATE lock (" + mode + ")");
        assertEquals(24, blocked.get(), "24 competing sales must be blocked (" + mode + ")");
        assertEquals(0, store.balance("t1", "DUNK-PANDA-10").available());
        assertEquals(1, store.balance("t1", "DUNK-PANDA-10").sold());

        // 2. Verify AES-256-GCM encryption at rest in SQL table
        var creds = new ChannelCredentials("t1", MarketplaceId.SHOPIFY, "https://acme.myshopify.com",
                "key-1", "super-secret-api", "shpat_live_secret_token", "ref-tok", "whsec_raw_secret", Map.of("locationId", "L1"));
        store.saveConnection(creds);

        try (Connection c = ds.getConnection();
             ResultSet rs = c.createStatement().executeQuery("SELECT access_token, webhook_secret FROM shelfmesh_channel_connections WHERE tenant_id = 't1'")) {
            assertTrue(rs.next());
            assertTrue(rs.getString(1).startsWith("enc:v1:"), "access_token MUST be AES-256-GCM encrypted in DB");
            assertNotEquals("shpat_live_secret_token", rs.getString(1));
            assertTrue(rs.getString(2).startsWith("enc:v1:"), "webhook_secret MUST be encrypted in DB");
        }

        var loaded = store.findConnection("t1", MarketplaceId.SHOPIFY).orElseThrow();
        assertEquals("shpat_live_secret_token", loaded.accessToken());
        assertEquals("whsec_raw_secret", loaded.webhookSecret());
        assertEquals("L1", loaded.extra("locationId", ""));

        // 3. Durable webhook deduplication
        assertTrue(store.recordWebhookIfNew("t1", MarketplaceId.SHOPIFY, "evt-99"));
        assertFalse(store.recordWebhookIfNew("t1", MarketplaceId.SHOPIFY, "evt-99"));

        // 4. Outbox enqueue -> claim -> retry -> dead-letter & complete
        var task = store.enqueueInventorySync("t1", MarketplaceId.EBAY, "DUNK-PANDA-10", 0, 2);
        var batch1 = store.claimPending(10, Instant.now().plusSeconds(1));
        assertEquals(1, batch1.size());
        assertEquals(task.taskId(), batch1.getFirst().taskId());
        store.markRetryOrDeadLetter(task.taskId(), "HTTP 429", Instant.now().minusSeconds(1));

        var batch2 = store.claimPending(10, Instant.now().plusSeconds(1));
        assertEquals(1, batch2.size());
        store.markRetryOrDeadLetter(task.taskId(), "Still 429", Instant.now().plusSeconds(60));
        assertEquals(1, store.listByStatus(OutboxStore.Status.DEAD_LETTER).size());

        // Replay dead-letter task -> back to PENDING and completes
        assertTrue(store.replayTask(task.taskId()));
        var batch3 = store.claimPending(10, Instant.now().plusSeconds(1));
        assertEquals(1, batch3.size());
        store.markCompleted(task.taskId());
        assertEquals(1, store.listByStatus(OutboxStore.Status.COMPLETED).size());

        // 5. SKU Mapping & Pricing Rule persistence
        var rule = new dev.shelfmesh.core.pricing.PricingRuleEngine.ChannelPricingRule(
                MarketplaceId.EBAY, new java.math.BigDecimal("12.5"), new java.math.BigDecimal("2.00"), new java.math.BigDecimal("150.00"), true);
        store.saveMapping(new dev.shelfmesh.core.storage.StorageSpi.SkuMappingStore.SkuMapping(
                "t1", "DUNK-PANDA-10", MarketplaceId.EBAY, "EBAY-OFFER-99", "INV-99", rule, Instant.now()));
        var loadedMap = store.findMapping("t1", "DUNK-PANDA-10", MarketplaceId.EBAY).orElseThrow();
        assertEquals("EBAY-OFFER-99", loadedMap.externalListingId());
        assertEquals(new java.math.BigDecimal("12.5"), loadedMap.pricingRule().markupPercent());

        // 6. Encrypted Outbound ERP Webhook subscriptions
        var sub = store.saveSubscription("t1", "https://erp.example.com/webhooks/shelfmesh", "erp_wh_secret_77");
        assertEquals(1, store.listSubscriptions("t1").size());
        assertEquals("erp_wh_secret_77", store.listSubscriptions("t1").getFirst().signingSecret());
        store.deleteSubscription("t1", sub.subscriptionId());
        assertEquals(0, store.listSubscriptions("t1").size());
    }
}

