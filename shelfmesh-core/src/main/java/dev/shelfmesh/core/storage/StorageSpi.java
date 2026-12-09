package dev.shelfmesh.core.storage;

import dev.shelfmesh.core.ledger.InventoryLedger.LedgerEntry;
import dev.shelfmesh.core.ledger.InventoryLedger.StockBalance;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Pluggable persistence &amp; caching SPIs for ShelfMesh.
 * Implementations can use Plain JDBC (PostgreSQL / MySQL), MongoDB, Caffeine, or Redis
 * without pulling Hibernate or any framework dependency into {@code shelfmesh-core}.
 */
public final class StorageSpi {
    private StorageSpi() {}

    /**
     * Durable ACID double-entry inventory ledger store.
     */
    public interface LedgerStore {
        LedgerEntry stockIn(String tenantId, String sku, int quantity, String idempotencyKey, String referenceId);
        LedgerEntry reserve(String tenantId, String sku, int quantity, MarketplaceId channel, String idempotencyKey, String orderRef);
        LedgerEntry commitSale(String tenantId, String sku, int quantity, MarketplaceId channel, String idempotencyKey, String orderRef);
        LedgerEntry release(String tenantId, String sku, int quantity, MarketplaceId channel, String idempotencyKey, String orderRef);
        LedgerEntry setAvailable(String tenantId, String sku, int newAvailable, String idempotencyKey, String reason);
        StockBalance balance(String tenantId, String sku);
        List<StockBalance> listBalances(String tenantId);
        List<LedgerEntry> history(String tenantId, String sku);
    }

    /**
     * Durable encrypted tenant channel credentials, SKU mappings, and webhook deduplication store.
     */
    public interface ConnectionStore {
        void saveConnection(ChannelCredentials credentials);
        Optional<ChannelCredentials> findConnection(String tenantId, MarketplaceId marketplace);
        Map<MarketplaceId, ChannelCredentials> listConnections(String tenantId);
        Set<String> listTenantIds();
        boolean recordWebhookIfNew(String tenantId, MarketplaceId marketplace, String eventId);
    }

    /**
     * Durable transactional outbox for resilient cross-marketplace fan-out retries across restarts.
     */
    public interface OutboxStore {
        enum Status { PENDING, IN_PROGRESS, COMPLETED, DEAD_LETTER }

        record OutboxTask(
                String taskId,
                String tenantId,
                MarketplaceId targetMarketplace,
                String sku,
                int targetQuantity,
                Status status,
                int attempts,
                int maxAttempts,
                Instant nextAttemptAt,
                String lastError,
                Instant createdAt
        ) {}

        OutboxTask enqueueInventorySync(String tenantId, MarketplaceId targetMarketplace, String sku, int targetQuantity, int maxAttempts);
        List<OutboxTask> claimPending(int batchSize, Instant now);
        void markCompleted(String taskId);
        void markRetryOrDeadLetter(String taskId, String errorMessage, Instant nextAttemptAt);
        boolean replayTask(String taskId);
        List<OutboxTask> listByStatus(Status status);
    }

    /**
     * Durable 1-to-N SKU ↔ Marketplace external ID &amp; channel pricing rule mapping store.
     */
    public interface SkuMappingStore {
        record SkuMapping(
                String tenantId,
                String sku,
                MarketplaceId marketplace,
                String externalListingId,
                String externalInventoryId,
                dev.shelfmesh.core.pricing.PricingRuleEngine.ChannelPricingRule pricingRule,
                Instant updatedAt
        ) {}

        void saveMapping(SkuMapping mapping);
        Optional<SkuMapping> findMapping(String tenantId, String sku, MarketplaceId marketplace);
        List<SkuMapping> listMappingsForSku(String tenantId, String sku);
        List<SkuMapping> listAllMappings(String tenantId);
    }

    /**
     * Durable customer ERP/WMS outbound webhook subscriptions.
     */
    public interface OutboundWebhookStore {
        record OutboundSubscription(
                String subscriptionId,
                String tenantId,
                String targetUrl,
                String signingSecret,
                boolean active,
                Instant createdAt
        ) {}

        OutboundSubscription saveSubscription(String tenantId, String targetUrl, String signingSecret);
        List<OutboundSubscription> listSubscriptions(String tenantId);
        void deleteSubscription(String tenantId, String subscriptionId);
    }

    /**
     * Pluggable telemetry hook (wired to Micrometer/Prometheus/OpenTelemetry in shelfmesh-server).
     */
    public interface SyncTelemetry {
        SyncTelemetry NOOP = new SyncTelemetry() {};
        default void recordSyncAttempt(MarketplaceId marketplace, boolean success, long durationMs) {}
        default void recordOversellBlocked(MarketplaceId marketplace, String sku) {}
        default void recordWebhookProcessed(MarketplaceId marketplace, boolean duplicate) {}
        default void recordDriftHealed(MarketplaceId marketplace, String sku) {}
    }

    /**
     * Pluggable cache contract (Caffeine in-process default, or Redis for multi-replica deployments).
     */
    public interface CacheStore {
        <T> Optional<T> get(String key, Class<T> type);
        void put(String key, Object value, Duration ttl);
        void evict(String key);
        void clear();
    }
}

