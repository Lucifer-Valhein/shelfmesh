package dev.shelfmesh.core.http;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

/**
 * Constant-time HMAC-SHA256 signing & verification utilities for marketplace webhooks and API requests
 * (Shopify, WooCommerce, TikTok Shop, Poizon, GOAT, StockX, eBay, Etsy).
 */
public final class HmacSigner {
    private static final HexFormat HEX = HexFormat.of();

    private HmacSigner() {}

    public static byte[] hmacSha256(String secret, byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(payload);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
        }
    }

    public static String hmacSha256Base64(String secret, byte[] payload) {
        return Base64.getEncoder().encodeToString(hmacSha256(secret, payload));
    }

    public static String hmacSha256Hex(String secret, byte[] payload) {
        return HEX.formatHex(hmacSha256(secret, payload));
    }

    public static String hmacSha256Hex(String secret, String payload) {
        return hmacSha256Hex(secret, payload.getBytes(StandardCharsets.UTF_8));
    }

    public static boolean verifyBase64(String secret, byte[] payload, String providedHeader) {
        if (secret == null || secret.isBlank() || providedHeader == null || providedHeader.isBlank()) {
            return false;
        }
        String expected = hmacSha256Base64(secret, payload);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                providedHeader.trim().getBytes(StandardCharsets.UTF_8)
        );
    }

    public static boolean verifyHex(String secret, byte[] payload, String providedHeader) {
        if (secret == null || secret.isBlank() || providedHeader == null || providedHeader.isBlank()) {
            return false;
        }
        String expected = hmacSha256Hex(secret, payload);
        String cleaned = providedHeader.trim().toLowerCase();
        if (cleaned.startsWith("sha256=")) {
            cleaned = cleaned.substring(7);
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                cleaned.getBytes(StandardCharsets.UTF_8)
        );
    }

    public static String headerIgnoreCase(Map<String, String> headers, String name) {
        if (headers == null || name == null) return null;
        for (var entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
