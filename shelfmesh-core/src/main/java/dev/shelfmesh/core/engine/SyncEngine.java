package dev.shelfmesh.core.engine;

import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.ChannelModels.InventoryLevel;
import dev.shelfmesh.core.model.ChannelModels.OAuthToken;
import dev.shelfmesh.core.model.Listing;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.model.Order;
import dev.shelfmesh.core.model.WebhookEvent;
import dev.shelfmesh.core.spi.AdapterRegistry;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.core.spi.MarketplaceException;
import dev.shelfmesh.core.storage.InMemoryStores;
import dev.shelfmesh.core.storage.StorageSpi.*;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Core multi-marketplace orchestration engine powered by Java 25 Virtual Threads &amp; ScopedValue.
 *
 * Pluggable persistence &amp; caching via {@link LedgerStore}, {@link ConnectionStore},
 * {@link OutboxStore}, and {@link CacheStore} (zero Hibernate, zero framework lock-in).
 */
public final class SyncEngine {

    public record ChannelSyncResult(
            MarketplaceId marketplace,
            boolean success,
            int syncedQuantity,
            boolean queuedInOutbox,
            String errorMessage
    ) {}

    public record FanOutReport(
            String tenantId,
            String sku,
            int authoritativeAvailable,
            List<ChannelSyncResult> results,
            Instant completedAt
    ) {
        public boolean allSucceeded() {
            return results.stream().allMatch(ChannelSyncResult::success);
        }
    }

    public record DriftItem(
            MarketplaceId marketplace,
            String sku,
            int ledgerAvailable,
            int marketplaceReported,
            boolean healed
    ) {}

    public record WebhookProcessingResult(
            boolean accepted,
            boolean duplicate,
            WebhookEvent event,
            List<FanOutReport> fanOutReports
    ) {}

    public record OutboxRunSummary(int claimed, int succeeded, int retriedOrDeadLettered) {}

    private final AdapterRegistry registry;
    private final LedgerStore ledger;
    private final ConnectionStore connections;
    private final OutboxStore outbox;
    private final CacheStore cache;
    private final int maxRetries;

    public SyncEngine(AdapterRegistry registry, LedgerStore ledger) {
        this(
                registry,
                ledger,
                new InMemoryStores.InMemoryConnectionStore(),
                new InMemoryStores.InMemoryOutboxStore(),
                new InMemoryStores.InMemoryCacheStore(),
                3
        );
    }

    public SyncEngine(
            AdapterRegistry registry,
            LedgerStore ledger,
            ConnectionStore connections,
            OutboxStore outbox,
            CacheStore cache,
            int maxRetries
    ) {
        this.registry = registry;
        this.ledger = ledger;
        this.connections = connections;
        this.outbox = outbox;
        this.cache = cache;
        this.maxRetries = Math.max(1, maxRetries);
    }

    public void connectChannel(ChannelCredentials credentials) {
        connections.saveConnection(credentials);
        cache.put(connCacheKey(credentials.tenantId(), credentials.marketplace()), credentials, Duration.ofMinutes(10));
    }

    public Map<MarketplaceId, ChannelCredentials> connectedChannels(String tenantId) {
        return connections.listConnections(tenantId);
    }

    public ChannelCredentials resolveConnection(String tenantId, MarketplaceId marketplace) {
        String key = connCacheKey(tenantId, marketplace);
        return cache.get(key, ChannelCredentials.class)
                .orElseGet(() -> {
                    ChannelCredentials found = connections.findConnection(tenantId, marketplace)
                            .orElseThrow(() -> new IllegalStateException(
                                    "Tenant '" + tenantId + "' has no credentials for " + marketplace.slug()));
                    cache.put(key, found, Duration.ofMinutes(10));
                    return found;
                });
    }

    private static String connCacheKey(String tenantId, MarketplaceId id) {
        return "conn:" + tenantId + ":" + id.slug();
    }

    public LedgerStore ledger() { return ledger; }
    public AdapterRegistry registry() { return registry; }
    public ConnectionStore connections() { return connections; }
    public OutboxStore outbox() { return outbox; }
    public CacheStore cache() { return cache; }

    /**
     * Publishes or updates a listing across target marketplaces concurrently on Java 25 Virtual Threads.
     */
    public List<Listing> publishListing(String tenantId, Listing listing, List<MarketplaceId> targetChannels) {
        var ctx = TenantContext.of(tenantId);
        return ScopedValue.where(TenantContext.CURRENT, ctx).call(() -> {
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Listing>> futures = new ArrayList<>();
                for (MarketplaceId id : targetChannels) {
                    ChannelCredentials creds = resolveConnection(tenantId, id);
                    MarketplaceAdapter adapter = registry.require(id);
                    futures.add(executor.submit(() -> executeWithRetry(() -> adapter.upsertListing(creds, listing))));
                }
                List<Listing> published = new ArrayList<>();
                for (Future<Listing> f : futures) {
                    published.add(f.get());
                }
                return published;
            } catch (Exception e) {
                throw new RuntimeException("Listing publish failed: " + e.getMessage(), e);
            }
        });
    }

    /**
     * Pushes the authoritative ledger balance for a SKU to all connected channels (excluding source).
     * Any channel that still fails after immediate retries is automatically persisted to {@link OutboxStore}
     * so zero anti-oversell updates are ever lost.
     */
    public FanOutReport fanOutInventory(String tenantId, String sku, MarketplaceId excludeChannel) {
        var ctx = TenantContext.of(tenantId);
        return ScopedValue.where(TenantContext.CURRENT, ctx).call(() -> {
            int available = ledger.balance(tenantId, sku).available();
            var channels = connectedChannels(tenantId);
            List<ChannelSyncResult> results = new ArrayList<>();

            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<ChannelSyncResult>> futures = new ArrayList<>();
                for (var entry : channels.entrySet()) {
                    MarketplaceId id = entry.getKey();
                    if (id == excludeChannel) continue;
                    ChannelCredentials creds = entry.getValue();
                    MarketplaceAdapter adapter = registry.require(id);

                    futures.add(executor.submit(() -> {
                        try {
                            InventoryLevel synced = executeWithRetry(() -> adapter.syncInventory(creds, sku, available));
                            return new ChannelSyncResult(id, true, synced.quantity(), false, null);
                        } catch (Exception ex) {
                            outbox.enqueueInventorySync(tenantId, id, sku, available, 5);
                            return new ChannelSyncResult(id, false, -1, true, ex.getMessage());
                        }
                    }));
                }
                for (Future<ChannelSyncResult> f : futures) {
                    results.add(f.get());
                }
            } catch (Exception e) {
                throw new RuntimeException("Inventory fan-out interrupted", e);
            }

            return new FanOutReport(tenantId, sku, available, results, Instant.now());
        });
    }

    /**
     * Drains pending outbox tasks (called by Quarkus {@code @Scheduled} worker or manual trigger).
     */
    public OutboxRunSummary processOutboxBatch(int batchSize) {
        List<OutboxStore.OutboxTask> batch = outbox.claimPending(batchSize, Instant.now());
        int ok = 0;
        int failed = 0;
        for (var task : batch) {
            try {
                ChannelCredentials creds = resolveConnection(task.tenantId(), task.targetMarketplace());
                MarketplaceAdapter adapter = registry.require(task.targetMarketplace());
                int latestAvailable = ledger.balance(task.tenantId(), task.sku()).available();
                adapter.syncInventory(creds, task.sku(), latestAvailable);
                outbox.markCompleted(task.taskId());
                ok++;
            } catch (Exception ex) {
                long backoffSec = Math.min(300, (long) Math.pow(2, task.attempts()) * 5L);
                outbox.markRetryOrDeadLetter(task.taskId(), ex.getMessage(), Instant.now().plusSeconds(backoffSec));
                failed++;
            }
        }
        return new OutboxRunSummary(batch.size(), ok, failed);
    }

    /**
     * Proactively refreshes OAuth tokens across all tenants &amp; OAuth-capable channels.
     */
    public int refreshAllOAuthTokens() {
        int refreshed = 0;
        for (String tenantId : connections.listTenantIds()) {
            for (var entry : connections.listConnections(tenantId).entrySet()) {
                ChannelCredentials creds = entry.getValue();
                if (creds.refreshToken() == null || creds.refreshToken().isBlank()) continue;
                MarketplaceAdapter adapter = registry.require(entry.getKey());
                if (!adapter.capabilities().contains(MarketplaceAdapter.AdapterCapability.OAUTH_REFRESH)) continue;
                try {
                    OAuthToken token = adapter.refreshToken(creds);
                    if (token != null && token.accessToken() != null && !token.accessToken().isBlank()) {
                        connectChannel(creds.withTokens(token.accessToken(), token.refreshToken()));
                        refreshed++;
                    }
                } catch (Exception ignored) {
                    // Logged by scheduler caller; keep refreshing remaining tenants
                }
            }
        }
        return refreshed;
    }

    /**
     * Verifies, deduplicates (durably via {@link ConnectionStore}), and processes an inbound marketplace webhook.
     */
    public WebhookProcessingResult handleWebhook(
            String tenantId,
            MarketplaceId marketplace,
            byte[] rawBody,
            Map<String, String> headers
    ) {
        ChannelCredentials creds = resolveConnection(tenantId, marketplace);
        MarketplaceAdapter adapter = registry.require(marketplace);

        if (!adapter.verifyWebhook(creds, rawBody, headers)) {
            throw new MarketplaceException.WebhookVerificationException(marketplace, "Invalid webhook signature");
        }

        WebhookEvent event = adapter.parseWebhook(rawBody, headers);
        if (!connections.recordWebhookIfNew(tenantId, marketplace, event.eventId())) {
            return new WebhookProcessingResult(true, true, event, List.of());
        }

        List<FanOutReport> reports = new ArrayList<>();
        switch (event) {
            case WebhookEvent.OrderCreated oc -> {
                for (Order.OrderItem item : oc.order().items()) {
                    String idem = "order:" + marketplace.slug() + ":" + oc.order().externalOrderId() + ":" + item.sku();
                    ledger.commitSale(tenantId, item.sku(), item.quantity(), marketplace, idem, oc.order().externalOrderId());
                    reports.add(fanOutInventory(tenantId, item.sku(), marketplace));
                }
            }
            case WebhookEvent.OrderCancelled cancel -> {
                if (cancel.sku() != null && cancel.restoredQuantity() > 0) {
                    String idem = "cancel:" + marketplace.slug() + ":" + cancel.externalOrderId() + ":" + cancel.sku();
                    ledger.release(tenantId, cancel.sku(), cancel.restoredQuantity(), marketplace, idem, cancel.externalOrderId());
                    reports.add(fanOutInventory(tenantId, cancel.sku(), marketplace));
                }
            }
            case WebhookEvent.InventoryChanged inv -> {
                String idem = "wh-inv:" + marketplace.slug() + ":" + inv.eventId();
                ledger.setAvailable(tenantId, inv.sku(), inv.newQuantity(), idem, "webhook:" + marketplace.slug());
                reports.add(fanOutInventory(tenantId, inv.sku(), marketplace));
            }
            case WebhookEvent.ListingUpdated _, WebhookEvent.UnknownEvent _ -> {
                // Recorded & acknowledged cleanly with no stock delta
            }
        }

        return new WebhookProcessingResult(true, false, event, reports);
    }

    /**
     * Checks all connected channels against the authoritative ledger and heals any stock drift automatically.
     */
    public List<DriftItem> reconcileDrift(String tenantId, List<String> skus, boolean autoHeal) {
        var channels = connectedChannels(tenantId);
        List<DriftItem> drifts = new ArrayList<>();

        for (String sku : skus) {
            int ledgerQty = ledger.balance(tenantId, sku).available();
            for (var entry : channels.entrySet()) {
                MarketplaceId id = entry.getKey();
                ChannelCredentials creds = entry.getValue();
                MarketplaceAdapter adapter = registry.require(id);

                InventoryLevel remote = executeWithRetry(() -> adapter.fetchInventory(creds, sku));
                if (remote.quantity() != ledgerQty) {
                    boolean healed = false;
                    if (autoHeal) {
                        executeWithRetry(() -> adapter.syncInventory(creds, sku, ledgerQty));
                        healed = true;
                    }
                    drifts.add(new DriftItem(id, sku, ledgerQty, remote.quantity(), healed));
                }
            }
        }
        return drifts;
    }

    /**
     * Reconciles every tracked SKU across every connected tenant (invoked by Quarkus {@code @Scheduled} job).
     */
    public List<DriftItem> reconcileAllTenants(boolean autoHeal) {
        List<DriftItem> allDrifts = new ArrayList<>();
        Set<String> tenants = connections.listTenantIds();
        for (String tenantId : tenants) {
            List<String> skus = ledger.listBalances(tenantId).stream()
                    .map(dev.shelfmesh.core.ledger.InventoryLedger.StockBalance::sku)
                    .toList();
            if (!skus.isEmpty()) {
                allDrifts.addAll(reconcileDrift(tenantId, skus, autoHeal));
            }
        }
        return allDrifts;
    }

    private <T> T executeWithRetry(Callable<T> action) {
        RuntimeException lastError = null;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                return action.call();
            } catch (MarketplaceException.RateLimitExceededException rle) {
                lastError = rle;
                if (attempt == maxRetries) throw rle;
                sleepQuietly(Math.min(50L * attempt, rle.retryAfter().toMillis()));
            } catch (MarketplaceException me) {
                lastError = me;
                if (!me.isRetryable() || attempt == maxRetries) throw me;
                sleepQuietly(30L * attempt);
            } catch (RuntimeException re) {
                throw re;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        throw lastError != null ? lastError : new IllegalStateException("Retry loop exhausted");
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(Math.max(1, millis));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
