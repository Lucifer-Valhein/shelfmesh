package dev.shelfmesh.core.ledger;

import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.storage.StorageSpi;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe, idempotent double-entry inventory ledger designed to prevent multi-channel overselling.
 *
 * Every mutation is keyed by {@code (tenantId, sku)}, serialized via a fine-grained per-SKU lock,
 * deduplicated by {@code idempotencyKey}, and recorded as an immutable {@link LedgerEntry}.
 */
public final class InventoryLedger implements StorageSpi.LedgerStore {

    public enum EntryType {
        STOCK_IN,
        RESERVE,
        COMMIT_SALE,
        RELEASE,
        ADJUST,
        RECONCILE
    }

    public record LedgerEntry(
            String entryId,
            String idempotencyKey,
            String tenantId,
            String sku,
            EntryType type,
            int deltaAvailable,
            int deltaReserved,
            int deltaSold,
            int balanceAvailable,
            int balanceReserved,
            int balanceSold,
            MarketplaceId sourceMarketplace,
            String referenceId,
            Instant timestamp
    ) {}

    public record StockBalance(
            String tenantId,
            String sku,
            int available,
            int reserved,
            int sold,
            Instant updatedAt
    ) {
        public int totalOnHand() {
            return available + reserved;
        }
    }

    public static final class OversellException extends RuntimeException {
        private final String sku;
        private final int requested;
        private final int available;

        public OversellException(String sku, int requested, int available) {
            super("Oversell blocked for SKU '" + sku + "': requested " + requested + ", available " + available);
            this.sku = sku;
            this.requested = requested;
            this.available = available;
        }

        public String sku() { return sku; }
        public int requested() { return requested; }
        public int available() { return available; }
    }

    private static final class MutableBucket {
        final ReentrantLock lock = new ReentrantLock();
        int available = 0;
        int reserved = 0;
        int sold = 0;
        Instant updatedAt = Instant.now();
        final List<LedgerEntry> entries = new ArrayList<>();
    }

    private final Map<String, MutableBucket> buckets = new ConcurrentHashMap<>();
    private final Map<String, LedgerEntry> idempotencyIndex = new ConcurrentHashMap<>();

    private String key(String tenantId, String sku) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(sku, "sku must not be null");
        return tenantId + "::" + sku;
    }

    private MutableBucket bucketFor(String tenantId, String sku) {
        return buckets.computeIfAbsent(key(tenantId, sku), _ -> new MutableBucket());
    }

    public LedgerEntry stockIn(String tenantId, String sku, int quantity, String idempotencyKey, String referenceId) {
        if (quantity <= 0) throw new IllegalArgumentException("stockIn quantity must be > 0");
        return apply(tenantId, sku, idempotencyKey, EntryType.STOCK_IN, quantity, 0, 0, null, referenceId, false);
    }

    public LedgerEntry reserve(String tenantId, String sku, int quantity, MarketplaceId channel, String idempotencyKey, String orderRef) {
        if (quantity <= 0) throw new IllegalArgumentException("reserve quantity must be > 0");
        return apply(tenantId, sku, idempotencyKey, EntryType.RESERVE, -quantity, quantity, 0, channel, orderRef, true);
    }

    public LedgerEntry commitSale(String tenantId, String sku, int quantity, MarketplaceId channel, String idempotencyKey, String orderRef) {
        if (quantity <= 0) throw new IllegalArgumentException("commitSale quantity must be > 0");
        return apply(tenantId, sku, idempotencyKey, EntryType.COMMIT_SALE, -quantity, 0, quantity, channel, orderRef, true);
    }

    public LedgerEntry release(String tenantId, String sku, int quantity, MarketplaceId channel, String idempotencyKey, String orderRef) {
        if (quantity <= 0) throw new IllegalArgumentException("release quantity must be > 0");
        return apply(tenantId, sku, idempotencyKey, EntryType.RELEASE, quantity, 0, -quantity, channel, orderRef, false);
    }

    public LedgerEntry setAvailable(String tenantId, String sku, int newAvailable, String idempotencyKey, String reason) {
        if (newAvailable < 0) throw new IllegalArgumentException("newAvailable must be >= 0");
        String idemKey = tenantId + "::" + idempotencyKey;
        LedgerEntry existing = idempotencyIndex.get(idemKey);
        if (existing != null) return existing;

        MutableBucket b = bucketFor(tenantId, sku);
        b.lock.lock();
        try {
            existing = idempotencyIndex.get(idemKey);
            if (existing != null) return existing;
            int delta = newAvailable - b.available;
            b.available = newAvailable;
            b.updatedAt = Instant.now();
            LedgerEntry entry = new LedgerEntry(
                    UUID.randomUUID().toString(), idempotencyKey, tenantId, sku, EntryType.ADJUST,
                    delta, 0, 0, b.available, b.reserved, b.sold, null, reason, b.updatedAt
            );
            b.entries.add(entry);
            idempotencyIndex.put(idemKey, entry);
            return entry;
        } finally {
            b.lock.unlock();
        }
    }

    private LedgerEntry apply(
            String tenantId,
            String sku,
            String idempotencyKey,
            EntryType type,
            int deltaAvailable,
            int deltaReserved,
            int deltaSold,
            MarketplaceId channel,
            String referenceId,
            boolean guardOversell
    ) {
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        String idemKey = tenantId + "::" + idempotencyKey;
        LedgerEntry existing = idempotencyIndex.get(idemKey);
        if (existing != null) {
            return existing;
        }

        MutableBucket b = bucketFor(tenantId, sku);
        b.lock.lock();
        try {
            existing = idempotencyIndex.get(idemKey);
            if (existing != null) {
                return existing;
            }
            if (guardOversell && (b.available + deltaAvailable) < 0) {
                throw new OversellException(sku, -deltaAvailable, b.available);
            }
            b.available = Math.max(0, b.available + deltaAvailable);
            b.reserved = Math.max(0, b.reserved + deltaReserved);
            b.sold = Math.max(0, b.sold + deltaSold);
            b.updatedAt = Instant.now();

            LedgerEntry entry = new LedgerEntry(
                    UUID.randomUUID().toString(),
                    idempotencyKey,
                    tenantId,
                    sku,
                    type,
                    deltaAvailable,
                    deltaReserved,
                    deltaSold,
                    b.available,
                    b.reserved,
                    b.sold,
                    channel,
                    referenceId,
                    b.updatedAt
            );
            b.entries.add(entry);
            idempotencyIndex.put(idemKey, entry);
            return entry;
        } finally {
            b.lock.unlock();
        }
    }

    public StockBalance balance(String tenantId, String sku) {
        MutableBucket b = buckets.get(key(tenantId, sku));
        if (b == null) {
            return new StockBalance(tenantId, sku, 0, 0, 0, Instant.now());
        }
        b.lock.lock();
        try {
            return new StockBalance(tenantId, sku, b.available, b.reserved, b.sold, b.updatedAt);
        } finally {
            b.lock.unlock();
        }
    }

    public List<StockBalance> listBalances(String tenantId) {
        List<StockBalance> results = new ArrayList<>();
        String prefix = tenantId + "::";
        for (var entry : buckets.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                String sku = entry.getKey().substring(prefix.length());
                results.add(balance(tenantId, sku));
            }
        }
        return results;
    }

    public List<LedgerEntry> history(String tenantId, String sku) {
        MutableBucket b = buckets.get(key(tenantId, sku));
        if (b == null) return List.of();
        b.lock.lock();
        try {
            return List.copyOf(b.entries);
        } finally {
            b.lock.unlock();
        }
    }
}
