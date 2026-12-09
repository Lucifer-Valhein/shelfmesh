package dev.shelfmesh.adapter.stockx;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.tck.MarketplaceAdapterTck;
import dev.shelfmesh.tck.StubHttpTransport;

import java.nio.charset.StandardCharsets;
import java.util.Map;

class StockXAdapterTckTest extends MarketplaceAdapterTck {

    @Override
    protected MarketplaceAdapter createAdapter() {
        var transport = new StubHttpTransport(req -> {
            if (req.url().contains("/oauth/token")) {
                return StubHttpTransport.okJson("""
                        {"access_token":"sx-jwt-token","refresh_token":"sx-ref","expires_in":43200}
                        """);
            }
            if (req.url().endsWith("/selling/listings") && req.method().equals("POST")) {
                return StubHttpTransport.okJson("""
                        {"listingId":"sx-ask-1001"}
                        """);
            }
            if (req.url().contains("/selling/listings?sku=")) {
                return StubHttpTransport.okJson("""
                        {"listings":[{"listingId":"sx-ask-1001","status":"ACTIVE","quantity":4}]}
                        """);
            }
            if (req.url().contains("/selling/orders/active")) {
                return StubHttpTransport.okJson("""
                        {"orders":[{"orderNumber":"SX-778899","sku":"AJ1-LOST-FOUND-10","amount":"425.00","currencyCode":"USD","product":{"productName":"Air Jordan 1"}}]}
                        """);
            }
            return StubHttpTransport.okJson("{}");
        });
        return new StockXAdapter(transport);
    }

    @Override
    protected ChannelCredentials sampleCredentials() {
        return new ChannelCredentials("tenant-1", MarketplaceId.STOCKX, "https://api.stockx.com/v2",
                "sx-api-key", "sx-client-secret", "sx-access-token", "sx-refresh-token", "sx_wh_secret", Map.of());
    }

    @Override
    protected SignedWebhookFixture sampleOrderWebhook(ChannelCredentials credentials) {
        byte[] body = """
                {"eventId":"evt-sx-1","eventType":"ORDER_CREATED","data":{"orderNumber":"SX-778899","sku":"AJ1-LOST-FOUND-10","amount":"425.00","currencyCode":"USD","product":{"productName":"AJ1"}}}
                """.trim().getBytes(StandardCharsets.UTF_8);
        String sig = "sha256=" + HmacSigner.hmacSha256Hex(credentials.webhookSecret(), body);
        return new SignedWebhookFixture(body, Map.of("X-StockX-Signature", sig), "SX-778899", "AJ1-LOST-FOUND-10");
    }
}
