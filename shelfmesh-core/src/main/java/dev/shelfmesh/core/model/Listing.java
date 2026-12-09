package dev.shelfmesh.core.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Canonical vendor-neutral product/listing payload sent to or retrieved from any marketplace.
 */
public record Listing(
        String sku,
        String externalListingId,
        MarketplaceId marketplace,
        String title,
        String description,
        String brand,
        String category,
        String size,
        String condition,
        String gtin,
        Money price,
        int quantity,
        ListingStatus status,
        List<String> imageUrls,
        Map<String, String> attributes,
        Instant updatedAt
) {
    public Listing {
        Objects.requireNonNull(sku, "sku must not be null");
        Objects.requireNonNull(title, "title must not be null");
        Objects.requireNonNull(price, "price must not be null");
        if (quantity < 0) {
            throw new IllegalArgumentException("quantity must be >= 0");
        }
        status = status == null ? ListingStatus.ACTIVE : status;
        imageUrls = imageUrls == null ? List.of() : List.copyOf(imageUrls);
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        updatedAt = updatedAt == null ? Instant.now() : updatedAt;
    }

    public Listing withExternalId(String newExternalId, MarketplaceId channel, ListingStatus newStatus) {
        return new Listing(
                sku, newExternalId, channel, title, description, brand, category,
                size, condition, gtin, price, quantity, newStatus, imageUrls, attributes, Instant.now()
        );
    }

    public Listing withQuantity(int newQuantity) {
        return new Listing(
                sku, externalListingId, marketplace, title, description, brand, category,
                size, condition, gtin, price, newQuantity,
                newQuantity == 0 ? ListingStatus.SOLD_OUT : status,
                imageUrls, attributes, Instant.now()
        );
    }

    public enum ListingStatus {
        DRAFT,
        ACTIVE,
        PAUSED,
        SOLD_OUT,
        DELISTED
    }
}
