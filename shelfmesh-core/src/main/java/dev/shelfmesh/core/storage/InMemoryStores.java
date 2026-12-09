package dev.shelfmesh.core.storage;

import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.storage.StorageSpi.*;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Zero-dependency in-memory implementations of {@link ConnectionStore}, {@link OutboxStore}, and {@link CacheStore}
 * used for zero-setup development, unit tests, and single-node sandbox runs.
 */
public final class InMemoryStores {
    private InMemoryStores() {}

    public static final class InMemoryConnectionStore implements ConnectionStore {
        private final Map<String, Map<MarketplaceId, ChannelCredentials>> tenants = new ConcurrentHashMap<>();
        private final Set<String> seenWebhooks = ConcurrentHashMap.newKeySet();

        @Override
        public void saveConnection(ChannelCredentials credentials) {
            tenants.computeIfAbsent(credentials.tenantId(), _ -> new ConcurrentHashMap<>())
                    .put(credentials.marketplace(), credentials);
        }

        @Override
        public Optional<ChannelCredentials> findConnection(String tenantId, MarketplaceId marketplace) {
            return Optional.ofNullable(tenants.getOrDefault(tenantId, Map.of()).get(marketplace));
        }

        @Override
        public Map<MarketplaceId, ChannelCredentials> listConnections(String tenantId) {
            return Map.copyOf(tenants.getOrDefault(tenantId, Map.of()));
        }

        @Override
        public Set<String> listTenantIds() {
            return Set.copyOf(tenants.keySet());
        }

        @Override
        public boolean recordWebhookIfNew(String tenantId, MarketplaceId marketplace, String eventId) {
            return seenWebhooks.add(tenantId + "::" + marketplace.slug() + "::" + eventId);
        }
    }

    public static final class InMemoryOutboxStore implements OutboxStore {
        private final Map<String, OutboxTask> tasks = new ConcurrentHashMap<>();

        @Override
        public OutboxTask enqueueInventorySync(String tenantId, MarketplaceId targetMarketplace, String sku, int targetQuantity, int maxAttempts) {
            String id = UUID.randomUUID().toString();
            OutboxTask task = new OutboxTask(
                    id, tenantId, targetMarketplace, sku, targetQuantity,
                    Status.PENDING, 0, Math.max(1, maxAttempts), Instant.now(), null, Instant.now()
            );
            tasks.put(id, task);
            return task;
        }

        @Override
        public synchronized List<OutboxTask> claimPending(int batchSize, Instant now) {
            List<OutboxTask> claimed = new ArrayList<>();
            for (var entry : tasks.entrySet()) {
                if (claimed.size() >= batchSize) break;
                OutboxTask t = entry.getValue();
                if (t.status() == Status.PENDING && !t.nextAttemptAt().isAfter(now)) {
                    OutboxTask inProgress = new OutboxTask(
                            t.taskId(), t.tenantId(), t.targetMarketplace(), t.sku(), t.targetQuantity(),
                            Status.IN_PROGRESS, t.attempts() + 1, t.maxAttempts(), t.nextAttemptAt(), t.lastError(), t.createdAt()
                    );
                    tasks.put(t.taskId(), inProgress);
                    claimed.add(inProgress);
                }
            }
            return claimed;
        }

        @Override
        public void markCompleted(String taskId) {
            tasks.computeIfPresent(taskId, (_, t) -> new OutboxTask(
                    t.taskId(), t.tenantId(), t.targetMarketplace(), t.sku(), t.targetQuantity(),
                    Status.COMPLETED, t.attempts(), t.maxAttempts(), t.nextAttemptAt(), null, t.createdAt()
            ));
        }

        @Override
        public void markRetryOrDeadLetter(String taskId, String errorMessage, Instant nextAttemptAt) {
            tasks.computeIfPresent(taskId, (_, t) -> {
                Status nextStatus = t.attempts() >= t.maxAttempts() ? Status.DEAD_LETTER : Status.PENDING;
                return new OutboxTask(
                        t.taskId(), t.tenantId(), t.targetMarketplace(), t.sku(), t.targetQuantity(),
                        nextStatus, t.attempts(), t.maxAttempts(), nextAttemptAt, errorMessage, t.createdAt()
                );
            });
        }

        @Override
        public boolean replayTask(String taskId) {
            OutboxTask updated = tasks.computeIfPresent(taskId, (_, t) -> new OutboxTask(
                    t.taskId(), t.tenantId(), t.targetMarketplace(), t.sku(), t.targetQuantity(),
                    Status.PENDING, 0, t.maxAttempts(), Instant.now(), null, t.createdAt()
            ));
            return updated != null;
        }

        @Override
        public List<OutboxTask> listByStatus(Status status) {
            return tasks.values().stream().filter(t -> t.status() == status).toList();
        }
    }

    public static final class InMemorySkuMappingStore implements SkuMappingStore {
        private final Map<String, SkuMapping> mappings = new ConcurrentHashMap<>();

        private static String k(String t, String sku, MarketplaceId mp) {
            return t + "::" + sku + "::" + mp.slug();
        }

        @Override
        public void saveMapping(SkuMapping mapping) {
            mappings.put(k(mapping.tenantId(), mapping.sku(), mapping.marketplace()), mapping);
        }

        @Override
        public Optional<SkuMapping> findMapping(String tenantId, String sku, MarketplaceId marketplace) {
            return Optional.ofNullable(mappings.get(k(tenantId, sku, marketplace)));
        }

        @Override
        public List<SkuMapping> listMappingsForSku(String tenantId, String sku) {
            String prefix = tenantId + "::" + sku + "::";
            return mappings.entrySet().stream().filter(e -> e.getKey().startsWith(prefix)).map(Map.Entry::getValue).toList();
        }

        @Override
        public List<SkuMapping> listAllMappings(String tenantId) {
            String prefix = tenantId + "::";
            return mappings.entrySet().stream().filter(e -> e.getKey().startsWith(prefix)).map(Map.Entry::getValue).toList();
        }
    }

    public static final class InMemoryOutboundWebhookStore implements OutboundWebhookStore {
        private final Map<String, OutboundSubscription> subs = new ConcurrentHashMap<>();

        @Override
        public OutboundSubscription saveSubscription(String tenantId, String targetUrl, String signingSecret) {
            String id = UUID.randomUUID().toString();
            var sub = new OutboundSubscription(id, tenantId, targetUrl, signingSecret, true, Instant.now());
            subs.put(id, sub);
            return sub;
        }

        @Override
        public List<OutboundSubscription> listSubscriptions(String tenantId) {
            return subs.values().stream().filter(s -> s.tenantId().equals(tenantId)).toList();
        }

        @Override
        public void deleteSubscription(String tenantId, String subscriptionId) {
            subs.computeIfPresent(subscriptionId, (_, s) -> s.tenantId().equals(tenantId) ? null : s);
        }
    }

    public static final class InMemoryCacheStore implements CacheStore {
        private record Entry(Object value, Instant expiresAt) {}
        private final Map<String, Entry> store = new ConcurrentHashMap<>();

        @Override
        public <T> Optional<T> get(String key, Class<T> type) {
            Entry e = store.get(key);
            if (e == null) return Optional.empty();
            if (e.expiresAt() != null && Instant.now().isAfter(e.expiresAt())) {
                store.remove(key);
                return Optional.empty();
            }
            return type.isInstance(e.value()) ? Optional.of(type.cast(e.value())) : Optional.empty();
        }

        @Override
        public void put(String key, Object value, Duration ttl) {
            Instant exp = (ttl != null && !ttl.isZero() && !ttl.isNegative()) ? Instant.now().plus(ttl) : null;
            store.put(key, new Entry(value, exp));
        }

        @Override
        public void evict(String key) {
            store.remove(key);
        }

        @Override
        public void clear() {
            store.clear();
        }
    }
}

