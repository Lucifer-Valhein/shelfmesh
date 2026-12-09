package dev.shelfmesh.adapter.tiktok;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.tck.MarketplaceAdapterTck;
import dev.shelfmesh.tck.StubHttpTransport;

import java.nio.charset.StandardCharsets;
import java.util.Map;

class TikTokShopAdapterTckTest extends MarketplaceAdapterTck {

    @Override
    protected MarketplaceAdapter createAdapter() {
        var transport = new StubHttpTransport(req -> {
            if (req.url().contains("/api/v2/token/refresh")) {
                return StubHttpTransport.okJson("""
                        {"code":0,"data":{"access_token":"tts-live-tok","refresh_token":"tts-ref","access_token_expire_in":86400}}
                        """);
            }
            if (req.url().contains("/product/202309/products") && !req.url().contains("deactivate") && !req.url().contains("inventory")) {
                return StubHttpTransport.okJson("""
                        {"code":0,"data":{"product_id":"TTS-PROD-909"}}
                        """);
            }
            if (req.url().contains("/inventory/search")) {
                return StubHttpTransport.okJson("""
                        {"code":0,"data":{"inventory":[{"seller_sku":"AJ1-LOST-FOUND-10","quantity":4}]}}
                        """);
            }
            if (req.url().contains("/orders/search")) {
                return StubHttpTransport.okJson("""
                        {"code":0,"data":{"orders":[{"id":"TTS-ORD-5544","payment":{"currency":"USD","total_amount":"425.00"},"line_items":[{"id":"1","seller_sku":"AJ1-LOST-FOUND-10","product_name":"AJ1","quantity":1,"sale_price":"425.00"}]}]}}
                        """);
            }
            return StubHttpTransport.okJson("""
                    {"code":0,"data":{}}
                    """);
        });
        return new TikTokShopAdapter(transport);
    }

    @Override
    protected ChannelCredentials sampleCredentials() {
        return new ChannelCredentials("tenant-1", MarketplaceId.TIKTOK_SHOP, "https://open-api.tiktokglobalshop.com",
                "tts-app-key", "tts-app-secret", "tts-access-token", "tts-refresh-token", "tts_wh_secret",
                Map.of("shopCipher", "CIPHER_US_1", "warehouseId", "WH_01"));
    }

    @Override
    protected SignedWebhookFixture sampleOrderWebhook(ChannelCredentials credentials) {
        byte[] body = """
                {"tts_notification_id":"evt-tts-1","type":1,"data":{"order_id":"TTS-ORD-5544","payment":{"currency":"USD","total_amount":"425.00"},"line_items":[{"id":"1","seller_sku":"AJ1-LOST-FOUND-10","product_name":"AJ1","quantity":1,"sale_price":"425.00"}]}}
                """.trim().getBytes(StandardCharsets.UTF_8);
        String sig = HmacSigner.hmacSha256Hex(credentials.webhookSecret(), body);
        return new SignedWebhookFixture(body, Map.of("X-TikTok-Signature", sig), "TTS-ORD-5544", "AJ1-LOST-FOUND-10");
    }
}
