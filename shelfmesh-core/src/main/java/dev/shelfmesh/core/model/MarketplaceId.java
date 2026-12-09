package dev.shelfmesh.core.model;

import java.util.Arrays;

/**
 * Canonical marketplace identifiers supported by ShelfMesh.
 */
public enum MarketplaceId {
    MOCK("mock", "Mock Sandbox"),
    SHOPIFY("shopify", "Shopify"),
    EBAY("ebay", "eBay"),
    GOAT("goat", "GOAT (Alias)"),
    STOCKX("stockx", "StockX"),
    POIZON("poizon", "Poizon (Dewu)"),
    WOOCOMMERCE("woocommerce", "WooCommerce"),
    ETSY("etsy", "Etsy"),
    TIKTOK_SHOP("tiktok-shop", "TikTok Shop"),
    WHATNOT("whatnot", "Whatnot");

    private final String slug;
    private final String displayName;

    MarketplaceId(String slug, String displayName) {
        this.slug = slug;
        this.displayName = displayName;
    }

    public String slug() {
        return slug;
    }

    public String displayName() {
        return displayName;
    }

    public static MarketplaceId fromSlug(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Marketplace slug must not be blank");
        }
        String normalized = raw.trim().toLowerCase().replace('_', '-');
        return Arrays.stream(values())
                .filter(m -> m.slug.equals(normalized) || m.name().equalsIgnoreCase(raw.trim()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown marketplace: " + raw));
    }
}
