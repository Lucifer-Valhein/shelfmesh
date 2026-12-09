package dev.shelfmesh.adapter.woocommerce;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.tck.MarketplaceAdapterTck;
import dev.shelfmesh.tck.StubHttpTransport;

import java.nio.charset.StandardCharsets;
import java.util.Map;

class WooCommerceAdapterTckTest extends MarketplaceAdapterTck {

    @Override
    protected MarketplaceAdapter createAdapter() {
        var transport = new StubHttpTransport(req -> {
            if (req.url().endsWith("/products") && req.method().equals("POST")) {
                return StubHttpTransport.okJson("""
                        {"id":3001,"sku":"AJ1-LOST-FOUND-10"}
                        """);
            }
            if (req.url().contains("/products?sku=")) {
                return StubHttpTransport.okJson("""
                        [{"id":3001,"sku":"AJ1-LOST-FOUND-10","stock_quantity":4}]
                        """);
            }
            if (req.url().contains("/orders?after=")) {
                return StubHttpTransport.okJson("""
                        [{"id":4001,"currency":"USD","total":"425.00","billing":{"first_name":"Sam","last_name":"Woo","email":"sam@example.com"},"line_items":[{"id":1,"sku":"AJ1-LOST-FOUND-10","name":"AJ1","quantity":1,"price":425.00}]}]
                        """);
            }
            return StubHttpTransport.okJson("{}");
        });
        return new WooCommerceAdapter(transport);
    }

    @Override
    protected ChannelCredentials sampleCredentials() {
        return new ChannelCredentials("tenant-1", MarketplaceId.WOOCOMMERCE, "https://shop.example.com",
                "ck_test_123", "cs_test_456", null, null, "wc_wh_secret", Map.of());
    }

    @Override
    protected SignedWebhookFixture sampleOrderWebhook(ChannelCredentials credentials) {
        byte[] body = """
                {"id":4001,"currency":"USD","total":"425.00","line_items":[{"id":1,"sku":"AJ1-LOST-FOUND-10","name":"AJ1","quantity":1,"price":425.00}]}
                """.trim().getBytes(StandardCharsets.UTF_8);
        String sig = HmacSigner.hmacSha256Base64(credentials.webhookSecret(), body);
        return new SignedWebhookFixture(
                body,
                Map.of("X-WC-Webhook-Signature", sig, "X-WC-Webhook-Topic", "order.created", "X-WC-Webhook-Delivery-ID", "wc-del-1"),
                "4001", "AJ1-LOST-FOUND-10"
        );
    }
}
