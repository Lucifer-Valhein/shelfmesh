package dev.shelfmesh.core;

import dev.shelfmesh.core.ledger.InventoryLedger;
import dev.shelfmesh.core.model.MarketplaceId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class InventoryLedgerTest {

    @Test
    void preventsOversellUnderConcurrentVirtualThreadContention() throws Exception {
        var ledger = new InventoryLedger();
        ledger.stockIn("tenant-1", "AJ1-CHICAGO-10", 1, "init-1", "PO-001");

        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger blocked = new AtomicInteger();

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                int idx = i;
                futures.add(exec.submit(() -> {
                    try {
                        MarketplaceId channel = idx % 2 == 0 ? MarketplaceId.SHOPIFY : MarketplaceId.EBAY;
                        ledger.commitSale("tenant-1", "AJ1-CHICAGO-10", 1, channel, "order-" + idx, "ORD-" + idx);
                        succeeded.incrementAndGet();
                    } catch (InventoryLedger.OversellException ex) {
                        blocked.incrementAndGet();
                    }
                }));
            }
            for (var f : futures) f.get();
        }

        assertEquals(1, succeeded.get(), "Exactly ONE marketplace sale must succeed for qty=1");
        assertEquals(49, blocked.get(), "49 competing concurrent sales must be blocked");

        var balance = ledger.balance("tenant-1", "AJ1-CHICAGO-10");
        assertEquals(0, balance.available());
        assertEquals(1, balance.sold());
    }

    @Test
    void deduplicatesIdempotentLedgerMutations() {
        var ledger = new InventoryLedger();
        ledger.stockIn("tenant-1", "YEEZY-350-9", 5, "in-1", "PO-1");

        var first = ledger.commitSale("tenant-1", "YEEZY-350-9", 2, MarketplaceId.STOCKX, "dup-key", "SX-100");
        var second = ledger.commitSale("tenant-1", "YEEZY-350-9", 2, MarketplaceId.STOCKX, "dup-key", "SX-100");

        assertEquals(first.entryId(), second.entryId());
        assertEquals(3, ledger.balance("tenant-1", "YEEZY-350-9").available());
        assertEquals(2, ledger.balance("tenant-1", "YEEZY-350-9").sold());
    }
}
