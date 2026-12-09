package dev.shelfmesh.core.engine;

import dev.shelfmesh.core.ledger.InventoryLedger;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.ChannelModels.InventoryLevel;
import dev.shelfmesh.core.model.ChannelModels.OAuthToken;
import dev.shelfmesh.core.model.Listing;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.model.Money;
import dev.shelfmesh.core.model.Order;
import dev.shelfmesh.core.model.WebhookEvent;
import dev.shelfmesh.core.pricing.PricingRuleEngine;
import dev.shelfmesh.core.ratelimit.TokenBucketRateLimiter;
import dev.shelfmesh.core.ratelimit.TokenBucketRateLimiter.ChannelRateLimiter;
import dev.shelfmesh.core.spi.AdapterRegistry;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.core.spi.MarketplaceException;
import dev.shelfmesh.core.storage.InMemoryStores;
import dev.shelfmesh.core.storage.StorageSpi.*;
import dev.shelfmesh.core.webhook.OutboundWebhookDispatcher;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Core multi-marketplace orchestration engine powered by Java 25 Virtual Threads &amp; ScopedValue.
 *
 * Combines:
 * - Proactive per-(tenant, marketplace) token-bucket rate limiting
 * - Fee-aware channel pricing rules &amp; 1-to-N SKU ↔ external-ID mapping vault
 * - Atomic double-entry anti-oversell ledger + durable transactional outbox fallback
 * - Signed outbound ERP webhook event dispatch + pluggable Micrometer/OTel telemetry hooks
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
            List<FanOutReport> fanOutReports,
            List<OutboundWebhookDispatcher.DeliveryResult> outboundDeliveries
    ) {}

    public record OutboxRunSummary(int claimed, int succeeded, int retriedOrDeadLettered) {}

    private final AdapterRegistry registry;
    private final LedgerStore ledger;
    private final ConnectionStore connections;
    private final OutboxStore outbox;
    private final SkuMappingStore skuMappings;
    private final OutboundWebhookStore outboundWebhooks;
    private final CacheStore cache;
    private final ChannelRateLimiter rateLimiter;
    private final PricingRuleEngine pricingEngine;
    private final OutboundWebhookDispatcher outboundDispatcher;
    private final SyncTelemetry telemetry;
    private final int maxRetries;

    public SyncEngine(AdapterRegistry registry, LedgerStore ledger) {
        this(
                registry,
                ledger,
                new InMemoryStores.InMemoryConnectionStore(),
                new InMemoryStores.InMemoryOutboxStore(),
                new InMemoryStores.InMemorySkuMappingStore(),
                new InMemoryStores.InMemoryOutboundWebhookStore(),
                new InMemoryStores.InMemoryCacheStore(),
                new TokenBucketRateLimiter.InMemoryTokenBucketLimiter(),
                new PricingRuleEngine(),
                new OutboundWebhookDispatcher(),
                SyncTelemetry.NOOP,
                3
        );
    }

    public SyncEngine(
            AdapterRegistry registry,
            LedgerStore ledger,
            ConnectionStore connections,
            OutboxStore outbox,
            SkuMappingStore skuMappings,
            OutboundWebhookStore outboundWebhooks,
            CacheStore cache,
            ChannelRateLimiter rateLimiter,
            PricingRuleEngine pricingEngine,
            OutboundWebhookDispatcher outboundDispatcher,
            SyncTelemetry telemetry,
            int maxRetries
    ) {
        this.registry = registry;
        this.ledger = ledger;
        this.connections = connections;
        this.outbox = outbox;
        this.skuMappings = skuMappings;
        this.outboundWebhooks = outboundWebhooks;
        this.cache = cache;
        this.rateLimiter = rateLimiter;
        this.pricingEngine = pricingEngine;
        this.outboundDispatcher = outboundDispatcher;
        this.telemetry = telemetry == null ? SyncTelemetry.NOOP : telemetry;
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

    private ChannelCredentials enrichWithSkuMapping(ChannelCredentials base, String tenantId, String sku, MarketplaceId id) {
        var opt = skuMappings.findMapping(tenantId, sku, id);
        if (opt.isEmpty()) return base;
        var m = opt.get();
        Map<String, String> merged = new HashMap<>(base.extras());
        if (m.externalListingId() != null && !m.externalListingId().isBlank()) {
            merged.put("listing:" + sku, m.externalListingId());
            merged.put("product:" + sku, m.externalListingId());
        }
        if (m.externalInventoryId() != null && !m.externalInventoryId().isBlank()) {
            merged.put("inventoryItem:" + sku, m.externalInventoryId());
        }
        return new ChannelCredentials(
                base.tenantId(), base.marketplace(), base.baseUrl(), base.apiKey(), base.apiSecret(),
                base.accessToken(), base.refreshToken(), base.webhookSecret(), merged
        );
    }

    private static String connCacheKey(String tenantId, MarketplaceId id) {
        return "conn:" + tenantId + ":" + id.slug();
    }

    public LedgerStore ledger() { return ledger; }
    public AdapterRegistry registry() { return registry; }
    public ConnectionStore connections() { return connections; }
    public OutboxStore outbox() { return outbox; }
    public SkuMappingStore skuMappings() { return skuMappings; }
    public OutboundWebhookStore outboundWebhooks() { return outboundWebhooks; }
    public CacheStore cache() { return cache; }

    /**
     * Publishes or updates a listing across target marketplaces concurrently on Java 25 Virtual Threads,
     * applying per-channel pricing rules automatically and saving returned external listing IDs to {@link SkuMappingStore}.
     */
    public List<Listing> publishListing(String tenantId, Listing listing, List<MarketplaceId> targetChannels) {
        var ctx = TenantContext.of(tenantId);
        return ScopedValue.where(TenantContext.CURRENT, ctx).call(() -> {
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Listing>> futures = new ArrayList<>();
                for (MarketplaceId id : targetChannels) {
                    ChannelCredentials creds = enrichWithSkuMapping(resolveConnection(tenantId, id), tenantId, listing.sku(), id);
                    MarketplaceAdapter adapter = registry.require(id);

                    var existingMap = skuMappings.findMapping(tenantId, listing.sku(), id);
                    Money channelPrice = existingMap
                            .map(m -> pricingEngine.calculate(listing.price(), m.pricingRule()))
                            .orElse(listing.price());
                    Listing channelListing = new Listing(
                            listing.sku(),
                            existingMap.map(SkuMappingStore.SkuMapping::externalListingId).orElse(listing.externalListingId()),
                            id, listing.title(), listing.description(), listing.brand(), listing.category(),
                            listing.size(), listing.condition(), listing.gtin(), channelPrice, listing.quantity(),
                            listing.status(), listing.imageUrls(), listing.attributes(), Instant.now()
                    );

                    futures.add(executor.submit(() -> {
                        rateLimiter.acquire(tenantId, id, adapter.rateLimitPolicy());
                        Listing saved = executeWithRetry(() -> adapter.upsertListing(creds, channelListing));
                        skuMappings.saveMapping(new SkuMappingStore.SkuMapping(
                                tenantId, listing.sku(), id, saved.externalListingId(),
                                existingMap.map(SkuMappingStore.SkuMapping::externalInventoryId).orElse(saved.externalListingId()),
                                existingMap.map(SkuMappingStore.SkuMapping::pricingRule).orElse(null),
                                Instant.now()
                        ));
                        return saved;
                    }));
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
     * Pushes the authoritative ledger balance for a SKU to all connected channels (excluding source),
     * paced by per-channel token-bucket rate limits and backed by the durable {@link OutboxStore}.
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
                    ChannelCredentials creds = enrichWithSkuMapping(entry.getValue(), tenantId, sku, id);
                    MarketplaceAdapter adapter = registry.require(id);

                    futures.add(executor.submit(() -> {
                        long start = System.nanoTime();
                        try {
                            rateLimiter.acquire(tenantId, id, adapter.rateLimitPolicy());
                            InventoryLevel synced = executeWithRetry(() -> adapter.syncInventory(creds, sku, available));
                            telemetry.recordSyncAttempt(id, true, (System.nanoTime() - start) / 1_000_000L);
                            return new ChannelSyncResult(id, true, synced.quantity(), false, null);
                        } catch (Exception ex) {
                            telemetry.recordSyncAttempt(id, false, (System.nanoTime() - start) / 1_000_000L);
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

    public OutboxRunSummary processOutboxBatch(int batchSize) {
        List<OutboxStore.OutboxTask> batch = outbox.claimPending(batchSize, Instant.now());
        int ok = 0;
        int failed = 0;
        for (var task : batch) {
            try {
                ChannelCredentials creds = enrichWithSkuMapping(
                        resolveConnection(task.tenantId(), task.targetMarketplace()),
                        task.tenantId(), task.sku(), task.targetMarketplace()
                );
                MarketplaceAdapter adapter = registry.require(task.targetMarketplace());
                rateLimiter.acquire(task.tenantId(), task.targetMarketplace(), adapter.rateLimitPolicy());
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
                } catch (Exception ignored) {}
            }
        }
        return refreshed;
    }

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
            telemetry.recordWebhookProcessed(marketplace, true);
            return new WebhookProcessingResult(true, true, event, List.of(), List.of());
        }
        telemetry.recordWebhookProcessed(marketplace, false);

        List<FanOutReport> reports = new ArrayList<>();
        switch (event) {
            case WebhookEvent.OrderCreated oc -> {
                for (Order.OrderItem item : oc.order().items()) {
                    String idem = "order:" + marketplace.slug() + ":" + oc.order().externalOrderId() + ":" + item.sku();
                    try {
                        ledger.commitSale(tenantId, item.sku(), item.quantity(), marketplace, idem, oc.order().externalOrderId());
                    } catch (InventoryLedger.OversellException ex) {
                        telemetry.recordOversellBlocked(marketplace, item.sku());
                        throw ex;
                    }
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
            case WebhookEvent.ListingUpdated _, WebhookEvent.UnknownEvent _ -> {}
        }

        var deliveries = outboundDispatcher.dispatch(outboundWebhooks.listSubscriptions(tenantId), tenantId, event);
        return new WebhookProcessingResult(true, false, event, reports, deliveries);
    }

    public List<DriftItem> reconcileDrift(String tenantId, List<String> skus, boolean autoHeal) {
        var channels = connectedChannels(tenantId);
        List<DriftItem> drifts = new ArrayList<>();

        for (String sku : skus) {
            int ledgerQty = ledger.balance(tenantId, sku).available();
            for (var entry : channels.entrySet()) {
                MarketplaceId id = entry.getKey();
                ChannelCredentials creds = enrichWithSkuMapping(entry.getValue(), tenantId, sku, id);
                MarketplaceAdapter adapter = registry.require(id);

                rateLimiter.acquire(tenantId, id, adapter.rateLimitPolicy());
                InventoryLevel remote = executeWithRetry(() -> adapter.fetchInventory(creds, sku));
                if (remote.quantity() != ledgerQty) {
                    boolean healed = false;
                    if (autoHeal) {
                        rateLimiter.acquire(tenantId, id, adapter.rateLimitPolicy());
                        executeWithRetry(() -> adapter.syncInventory(creds, sku, ledgerQty));
                        telemetry.recordDriftHealed(id, sku);
                        healed = true;
                    }
                    drifts.add(new DriftItem(id, sku, ledgerQty, remote.quantity(), healed));
                }
            }
        }
        return drifts;
    }

    public List<DriftItem> reconcileAllTenants(boolean autoHeal) {
        List<DriftItem> allDrifts = new ArrayList<>();
        Set<String> tenants = connections.listTenantIds();
        for (String tenantId : tenants) {
            List<String> skus = ledger.listBalances(tenantId).stream()
                    .map(InventoryLedger.StockBalance::sku)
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
        try { Thread.sleep(Math.max(1, millis)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
