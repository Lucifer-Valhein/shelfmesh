package dev.shelfmesh.core.http;

import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceException;

import java.time.Duration;

/**
 * Maps HTTP responses consistently into ShelfMesh's sealed {@link MarketplaceException} hierarchy.
 */
public final class AdapterHttpHelper {
    private AdapterHttpHelper() {}

    public static HttpTransport.HttpResponse checkResponse(MarketplaceId id, HttpTransport.HttpResponse res) {
        if (res.is2xx()) {
            return res;
        }
        int code = res.statusCode();
        if (code == 429) {
            String retryHeader = HmacSigner.headerIgnoreCase(res.headers(), "retry-after");
            long seconds = 2;
            if (retryHeader != null) {
                try {
                    seconds = Math.max(1, Long.parseLong(retryHeader.trim()));
                } catch (NumberFormatException ignored) {}
            }
            throw new MarketplaceException.RateLimitExceededException(
                    id, Duration.ofSeconds(seconds), "HTTP 429 Rate limit exceeded: " + truncate(res.body())
            );
        }
        if (code == 401 || code == 403) {
            throw new MarketplaceException.AuthExpiredException(
                    id, "HTTP " + code + " Authentication rejected: " + truncate(res.body())
            );
        }
        if (code >= 400 && code < 500) {
            throw new MarketplaceException.ListingRejectedException(
                    id, code, "HTTP " + code + " Client error: " + truncate(res.body())
            );
        }
        throw new MarketplaceException.TransientNetworkException(
                id, code, "HTTP " + code + " Upstream error: " + truncate(res.body()), null
        );
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }
}
