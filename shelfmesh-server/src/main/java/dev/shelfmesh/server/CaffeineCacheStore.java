package dev.shelfmesh.server;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dev.shelfmesh.core.storage.StorageSpi.CacheStore;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Bounded high-throughput in-process Caffeine implementation of {@link CacheStore}.
 * Swap with a RedisCacheStore when scaling horizontally across multiple gateway pods.
 */
public final class CaffeineCacheStore implements CacheStore {

    private record TimedValue(Object value, Instant expiresAt) {}

    private final Cache<String, TimedValue> cache;

    public CaffeineCacheStore(long maxEntries) {
        this.cache = Caffeine.newBuilder()
                .maximumSize(maxEntries)
                .expireAfterWrite(Duration.ofHours(1))
                .build();
    }

    @Override
    public <T> Optional<T> get(String key, Class<T> type) {
        TimedValue tv = cache.getIfPresent(key);
        if (tv == null) return Optional.empty();
        if (tv.expiresAt() != null && Instant.now().isAfter(tv.expiresAt())) {
            cache.invalidate(key);
            return Optional.empty();
        }
        return type.isInstance(tv.value()) ? Optional.of(type.cast(tv.value())) : Optional.empty();
    }

    @Override
    public void put(String key, Object value, Duration ttl) {
        Instant exp = (ttl != null && !ttl.isZero() && !ttl.isNegative()) ? Instant.now().plus(ttl) : null;
        cache.put(key, new TimedValue(value, exp));
    }

    @Override
    public void evict(String key) {
        cache.invalidate(key);
    }

    @Override
    public void clear() {
        cache.invalidateAll();
    }
}

