package dev.shelfmesh.server;

import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.security.CredentialCipher;
import dev.shelfmesh.core.storage.StorageSpi.OutboxStore;
import dev.shelfmesh.store.jdbc.JdbcShelfMeshStore;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Proves Option 2 (Embedded Mode): when ShelfMesh runs in {@code JTA_MANAGED} mode inside Quarkus,
 * ShelfMesh's ledger &amp; outbox writes participate in the container's Narayana JTA transaction —
 * rolling back atomically if the surrounding domain/Hibernate operation fails!
 */
@QuarkusTest
class JtaAtomicRollbackTest {

    @Inject
    DataSource dataSource;

    @Inject
    UserTransaction userTransaction;

    @Test
    void rollsBackLedgerAndOutboxAtomicallyWhenEnclosingJtaTransactionFails() throws Exception {
        var jtaStore = new JdbcShelfMeshStore(
                dataSource,
                new CredentialCipher("shelfmesh-jta-test-key-2026-32bytes"),
                JdbcShelfMeshStore.TransactionMode.JTA_MANAGED
        );
        jtaStore.initializeSchema();

        String tenant = "jta-embedded-store";
        String sku = "JTA-ROLLBACK-SKU-1";

        // 1. Commit an initial stock-in inside a JTA transaction
        userTransaction.begin();
        jtaStore.stockIn(tenant, sku, 3, "jta-init-1", "PO-JTA-1");
        userTransaction.commit();
        assertEquals(3, jtaStore.balance(tenant, sku).available());

        // 2. Start a second JTA transaction: commit sale + enqueue outbox, then force ROLLBACK (simulating Hibernate failure)
        userTransaction.begin();
        jtaStore.commitSale(tenant, sku, 2, MarketplaceId.SHOPIFY, "jta-sale-abort", "ORD-ABORT");
        jtaStore.enqueueInventorySync(tenant, MarketplaceId.EBAY, sku, 1, 5);
        userTransaction.rollback();

        // 3. Verify BOTH ledger balance and outbox rolled back completely — zero phantom drift!
        assertEquals(3, jtaStore.balance(tenant, sku).available(), "Available stock must roll back to 3");
        assertEquals(0, jtaStore.balance(tenant, sku).sold(), "Sold count must roll back to 0");
        boolean anyPhantomOutbox = jtaStore.listByStatus(OutboxStore.Status.PENDING).stream()
                .anyMatch(t -> tenant.equals(t.tenantId()) && sku.equals(t.sku()));
        assertFalse(anyPhantomOutbox, "Rolled-back JTA transaction must leave zero phantom outbox tasks");
    }
}
