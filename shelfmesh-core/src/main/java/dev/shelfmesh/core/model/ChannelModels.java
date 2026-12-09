package dev.shelfmesh.core.model;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * Shared value objects for credentials, OAuth tokens, inventory snapshots, tracking, and rate limits.
 */
public final class ChannelModels {
    private ChannelModels() {}

    public record ChannelCredentials(
            String tenantId,
            MarketplaceId marketplace,
            String baseUrl,
            String apiKey,
            String apiSecret,
            String accessToken,
            String refreshToken,
            String webhookSecret,
            Map<String, String> extras
    ) {
        public ChannelCredentials {
            Objects.requireNonNull(tenantId, "tenantId must not be null");
            Objects.requireNonNull(marketplace, "marketplace must not be null");
            extras = extras == null ? Map.of() : Map.copyOf(extras);
        }

        public String extra(String key, String defaultValue) {
            return extras.getOrDefault(key, defaultValue);
        }

        public ChannelCredentials withTokens(String newAccessToken, String newRefreshToken) {
            return new ChannelCredentials(
                    tenantId, marketplace, baseUrl, apiKey, apiSecret,
                    newAccessToken, newRefreshToken != null ? newRefreshToken : refreshToken,
                    webhookSecret, extras
            );
        }
    }

    public record OAuthToken(
            String accessToken,
            String refreshToken,
            String tokenType,
            Instant expiresAt
    ) {
        public boolean isExpired() {
            return expiresAt != null && Instant.now().isAfter(expiresAt.minusSeconds(30));
        }
    }

    public record InventoryLevel(
            String sku,
            MarketplaceId marketplace,
            int quantity,
            String externalLocationId,
            Instant syncedAt
    ) {
        public InventoryLevel {
            Objects.requireNonNull(sku);
            Objects.requireNonNull(marketplace);
            syncedAt = syncedAt == null ? Instant.now() : syncedAt;
        }
    }

    public record ShipmentTracking(
            String externalOrderId,
            String carrier,
            String trackingNumber,
            String trackingUrl
    ) {
        public ShipmentTracking {
            Objects.requireNonNull(externalOrderId);
            Objects.requireNonNull(carrier);
            Objects.requireNonNull(trackingNumber);
        }
    }

    public record RateLimitPolicy(
            int requestsPerSecond,
            int burstCapacity,
            String notes
    ) {}
}
