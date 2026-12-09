package dev.shelfmesh.core.ratelimit;

import dev.shelfmesh.core.model.ChannelModels.RateLimitPolicy;
import dev.shelfmesh.core.model.MarketplaceId;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Proactive per-(tenant, marketplace) rate-limiter SPI + in-process token-bucket implementation.
 * Prevents HTTP 429 bursts and seller-account throttling by pacing outbound requests before hitting the network.
 */
public final class TokenBucketRateLimiter {

    public interface ChannelRateLimiter {
        /**
         * Acquires 1 permit for {@code (tenantId, marketplace)} under {@code policy}, blocking the current
         * Virtual Thread briefly if the bucket is temporarily depleted.
         */
        void acquire(String tenantId, MarketplaceId marketplace, RateLimitPolicy policy);
    }

    private static final class Bucket {
        private double tokens;
        private long lastRefillNanos;

        Bucket(double initialTokens) {
            this.tokens = initialTokens;
            this.lastRefillNanos = System.nanoTime();
        }

        synchronized long tryConsumeOrWaitMs(int refillPerSec, int burst) {
            long now = System.nanoTime();
            double elapsedSec = (now - lastRefillNanos) / 1_000_000_000.0;
            if (elapsedSec > 0) {
                tokens = Math.min(burst, tokens + elapsedSec * refillPerSec);
                lastRefillNanos = now;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return 0L;
            }
            double deficit = 1.0 - tokens;
            return Math.max(1L, (long) Math.ceil((deficit / Math.max(1, refillPerSec)) * 1000.0));
        }
    }

    public static final class InMemoryTokenBucketLimiter implements ChannelRateLimiter {
        private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

        @Override
        public void acquire(String tenantId, MarketplaceId marketplace, RateLimitPolicy policy) {
            if (policy == null || policy.requestsPerSecond() <= 0) return;
            int rps = Math.max(1, policy.requestsPerSecond());
            int burst = Math.max(rps, policy.burstCapacity());
            String key = tenantId + "::" + marketplace.slug();
            Bucket bucket = buckets.computeIfAbsent(key, _ -> new Bucket(burst));

            while (true) {
                long waitMs = bucket.tryConsumeOrWaitMs(rps, burst);
                if (waitMs == 0L) return;
                try {
                    Thread.sleep(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Rate limiter interrupted", e);
                }
            }
        }
    }
}
