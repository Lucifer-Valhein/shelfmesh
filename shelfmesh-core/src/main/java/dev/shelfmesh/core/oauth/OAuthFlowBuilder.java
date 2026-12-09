package dev.shelfmesh.core.oauth;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.model.MarketplaceId;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/**
 * Generates OAuth2 authorization URLs and stateless HMAC-signed CSRF {@code state} tokens
 * so external ERPs/apps can onboard sellers in 1 click for Shopify, eBay, StockX, GOAT, Etsy, TikTok Shop, and Poizon.
 */
public final class OAuthFlowBuilder {

    public record AuthorizationIntent(
            MarketplaceId marketplace,
            String tenantId,
            String authorizeUrl,
            String state,
            Instant expiresAt
    ) {}

    private final String stateSigningSecret;

    public OAuthFlowBuilder(String stateSigningSecret) {
        this.stateSigningSecret = stateSigningSecret;
    }

    public AuthorizationIntent buildAuthorizeUrl(
            MarketplaceId marketplace,
            String tenantId,
            String clientId,
            String redirectUri,
            Map<String, String> extras
    ) {
        Instant expiresAt = Instant.now().plusSeconds(600);
        String nonce = UUID.randomUUID().toString().substring(0, 8);
        String rawState = tenantId + "|" + marketplace.slug() + "|" + expiresAt.getEpochSecond() + "|" + nonce;
        String sig = HmacSigner.hmacSha256Hex(stateSigningSecret, rawState).substring(0, 24);
        String signedState = Base64.getUrlEncoder().withoutPadding()
                .encodeToString((rawState + "|" + sig).getBytes(StandardCharsets.UTF_8));

        String encClient = enc(clientId == null ? "" : clientId);
        String encRedirect = enc(redirectUri == null ? "" : redirectUri);
        String encState = enc(signedState);

        String url = switch (marketplace) {
            case SHOPIFY -> {
                String shop = extras.getOrDefault("shopDomain", "demo.myshopify.com");
                String scopes = extras.getOrDefault("scopes", "read_products,write_products,read_inventory,write_inventory,read_orders,write_fulfillments");
                yield "https://" + shop + "/admin/oauth/authorize?client_id=" + encClient + "&scope=" + enc(scopes)
                        + "&redirect_uri=" + encRedirect + "&state=" + encState;
            }
            case EBAY -> {
                String scopes = extras.getOrDefault("scopes", "https://api.ebay.com/oauth/api_scope/sell.inventory https://api.ebay.com/oauth/api_scope/sell.fulfillment");
                yield "https://auth.ebay.com/oauth2/authorize?client_id=" + encClient + "&response_type=code&redirect_uri="
                        + encRedirect + "&scope=" + enc(scopes) + "&state=" + encState;
            }
            case STOCKX -> "https://accounts.stockx.com/authorize?response_type=code&client_id=" + encClient
                    + "&redirect_uri=" + encRedirect + "&scope=offline_access%20openid&audience=gateway.stockx.com&state=" + encState;
            case GOAT -> "https://api.alias.org/oauth/authorize?response_type=code&client_id=" + encClient
                    + "&redirect_uri=" + encRedirect + "&state=" + encState;
            case ETSY -> {
                String scopes = extras.getOrDefault("scopes", "listings_r listings_w transactions_r transactions_w");
                yield "https://www.etsy.com/oauth/connect?response_type=code&client_id=" + encClient
                        + "&redirect_uri=" + encRedirect + "&scope=" + enc(scopes) + "&state=" + encState;
            }
            case TIKTOK_SHOP -> "https://services.tiktokshop.com/open/authorize?app_key=" + encClient
                    + "&redirect_uri=" + encRedirect + "&state=" + encState;
            case POIZON -> "https://open.poizon.com/oauth/authorize?app_key=" + encClient
                    + "&redirect_uri=" + encRedirect + "&state=" + encState;
            case WHATNOT -> "https://api.whatnot.com/oauth/authorize?response_type=code&client_id=" + encClient
                    + "&redirect_uri=" + encRedirect + "&state=" + encState;
            case WOOCOMMERCE -> {
                String store = extras.getOrDefault("storeUrl", "https://store.example.com").replaceAll("/+$", "");
                yield store + "/wc-auth/v1/authorize?app_name=ShelfMesh&scope=read_write&user_id=" + enc(tenantId)
                        + "&return_url=" + encRedirect + "&callback_url=" + encRedirect;
            }
            case MOCK -> "https://sandbox.shelfmesh.dev/oauth/authorize?client_id=" + encClient
                    + "&redirect_uri=" + encRedirect + "&state=" + encState;
        };

        return new AuthorizationIntent(marketplace, tenantId, url, signedState, expiresAt);
    }

    /**
     * Verifies HMAC signature and expiration of an OAuth2 {@code state} parameter, returning the authenticated tenantId.
     */
    public String verifyState(String signedState, MarketplaceId expectedMarketplace) {
        if (signedState == null || signedState.isBlank()) {
            throw new IllegalArgumentException("Missing OAuth state parameter");
        }
        String decoded = new String(Base64.getUrlDecoder().decode(signedState), StandardCharsets.UTF_8);
        String[] parts = decoded.split("\\|");
        if (parts.length != 5) {
            throw new IllegalArgumentException("Malformed OAuth state token");
        }
        String raw = parts[0] + "|" + parts[1] + "|" + parts[2] + "|" + parts[3];
        String expectedSig = HmacSigner.hmacSha256Hex(stateSigningSecret, raw).substring(0, 24);
        if (!MessageDigest.isEqual(expectedSig.getBytes(StandardCharsets.UTF_8), parts[4].getBytes(StandardCharsets.UTF_8))) {
            throw new IllegalArgumentException("Invalid OAuth state signature (CSRF check failed)");
        }
        long exp = Long.parseLong(parts[2]);
        if (Instant.now().getEpochSecond() > exp) {
            throw new IllegalArgumentException("OAuth state expired");
        }
        if (!expectedMarketplace.slug().equals(parts[1])) {
            throw new IllegalArgumentException("OAuth state marketplace mismatch");
        }
        return parts[0];
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
