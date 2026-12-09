package dev.shelfmesh.adapter.shopify;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.tck.MarketplaceAdapterTck;
import dev.shelfmesh.tck.StubHttpTransport;

import java.nio.charset.StandardCharsets;
import java.util.Map;

class ShopifyAdapterTckTest extends MarketplaceAdapterTck {

    @Override
    protected MarketplaceAdapter createAdapter() {
        var transport = new StubHttpTransport(req -> {
            if (req.url().contains("/products") && req.method().equals("POST")) {
                return StubHttpTransport.okJson("""
                        {"product":{"id":987654321,"title":"Air Jordan 1"}}
                        """);
            }
            if (req.url().contains("/inventory_levels.json")) {
                return StubHttpTransport.okJson("""
                        {"inventory_levels":[{"inventory_item_id":"AJ1-LOST-FOUND-10","available":4}]}
                        """);
            }
            if (req.url().contains("/orders.json")) {
                return StubHttpTransport.okJson("""
                        {"orders":[{"id":"5001","name":"#1001","currency":"USD","total_price":"425.00","email":"buyer@example.com","line_items":[{"id":"11","sku":"AJ1-LOST-FOUND-10","title":"AJ1","quantity":1,"price":"425.00"}]}]}
                        """);
            }
            return StubHttpTransport.okJson("{}");
        });
        return new ShopifyAdapter(transport);
    }

    @Override
    protected ChannelCredentials sampleCredentials() {
        return new ChannelCredentials("tenant-1", MarketplaceId.SHOPIFY, "https://demo.myshopify.com",
                "sh-client", "sh-secret", "shpat_test_token", null, "shpss_webhook_secret",
                Map.of("locationId", "777001"));
    }

    @Override
    protected SignedWebhookFixture sampleOrderWebhook(ChannelCredentials credentials) {
        byte[] body = """
                {"id":"5001","name":"#1001","currency":"USD","total_price":"425.00","line_items":[{"id":"1","sku":"AJ1-LOST-FOUND-10","title":"AJ1","quantity":1,"price":"425.00"}]}
                """.trim().getBytes(StandardCharsets.UTF_8);
        String hmac = HmacSigner.hmacSha256Base64(credentials.webhookSecret(), body);
        return new SignedWebhookFixture(
                body,
                Map.of("X-Shopify-Hmac-Sha256", hmac, "X-Shopify-Topic", "orders/create", "X-Shopify-Webhook-Id", "wh-sh-1"),
                "5001", "AJ1-LOST-FOUND-10"
        );
    }
}
