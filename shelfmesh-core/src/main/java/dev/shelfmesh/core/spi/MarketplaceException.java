package dev.shelfmesh.core.spi;

import dev.shelfmesh.core.model.MarketplaceId;

import java.time.Duration;

/**
 * Sealed exception hierarchy for deterministic retry, circuit-breaker, and dead-letter handling.
 */
public sealed class MarketplaceException extends RuntimeException
        permits MarketplaceException.RateLimitExceededException,
                MarketplaceException.AuthExpiredException,
                MarketplaceException.ListingRejectedException,
                MarketplaceException.TransientNetworkException,
                MarketplaceException.WebhookVerificationException {

    private final MarketplaceId marketplace;
    private final int statusCode;
    private final boolean retryable;

    protected MarketplaceException(MarketplaceId marketplace, int statusCode, boolean retryable, String message, Throwable cause) {
        super("[" + marketplace.slug() + "] " + message, cause);
        this.marketplace = marketplace;
        this.statusCode = statusCode;
        this.retryable = retryable;
    }

    public MarketplaceId marketplace() { return marketplace; }
    public int statusCode() { return statusCode; }
    public boolean isRetryable() { return retryable; }

    public static final class RateLimitExceededException extends MarketplaceException {
        private final Duration retryAfter;

        public RateLimitExceededException(MarketplaceId marketplace, Duration retryAfter, String message) {
            super(marketplace, 429, true, message, null);
            this.retryAfter = retryAfter == null ? Duration.ofSeconds(1) : retryAfter;
        }

        public Duration retryAfter() { return retryAfter; }
    }

    public static final class AuthExpiredException extends MarketplaceException {
        public AuthExpiredException(MarketplaceId marketplace, String message) {
            super(marketplace, 401, true, message, null);
        }
    }

    public static final class ListingRejectedException extends MarketplaceException {
        public ListingRejectedException(MarketplaceId marketplace, int statusCode, String message) {
            super(marketplace, statusCode, false, message, null);
        }
    }

    public static final class TransientNetworkException extends MarketplaceException {
        public TransientNetworkException(MarketplaceId marketplace, int statusCode, String message, Throwable cause) {
            super(marketplace, statusCode, true, message, cause);
        }
    }

    public static final class WebhookVerificationException extends MarketplaceException {
        public WebhookVerificationException(MarketplaceId marketplace, String message) {
            super(marketplace, 401, false, message, null);
        }
    }
}
