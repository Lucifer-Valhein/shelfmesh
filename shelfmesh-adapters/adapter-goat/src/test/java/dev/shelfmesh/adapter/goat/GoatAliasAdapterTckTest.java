package dev.shelfmesh.adapter.goat;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.tck.MarketplaceAdapterTck;
import dev.shelfmesh.tck.StubHttpTransport;

import java.nio.charset.StandardCharsets;
import java.util.Map;

class GoatAliasAdapterTckTest extends MarketplaceAdapterTck {

    @Override
    protected MarketplaceAdapter createAdapter() {
        var transport = new StubHttpTransport(req -> {
            if (req.url().contains("/oauth/token")) {
                return StubHttpTransport.okJson("""
                        {"access_token":"alias-live-token","refresh_token":"alias-ref","expires_in":3600}
                        """);
            }
            if (req.url().endsWith("/listings") && req.method().equals("POST")) {
                return StubHttpTransport.okJson("""
                        {"listing":{"id":"alias-lst-701","status":"LISTING_STATUS_ACTIVE"}}
                        """);
            }
            if (req.url().contains("/listings?sku=")) {
                return StubHttpTransport.okJson("""
                        {"listings":[{"id":"alias-lst-701","status":"LISTING_STATUS_ACTIVE","quantity":4}]}
                        """);
            }
            if (req.url().contains("/orders") && req.method().equals("GET")) {
                return StubHttpTransport.okJson("""
                        {"orders":[{"id":"GOAT-9001","sku":"AJ1-LOST-FOUND-10","catalog_name":"Air Jordan 1","price_cents":42500,"size":"10"}]}
                        """);
            }
            return StubHttpTransport.okJson("{}");
        });
        return new GoatAliasAdapter(transport);
    }

    @Override
    protected ChannelCredentials sampleCredentials() {
        return new ChannelCredentials("tenant-1", MarketplaceId.GOAT, "https://api.alias.org/api/v1",
                "goat-key", "goat-secret", "alias-token", "alias-refresh", "goat_wh_secret", Map.of());
    }

    @Override
    protected SignedWebhookFixture sampleOrderWebhook(ChannelCredentials credentials) {
        byte[] body = """
                {"event_id":"evt-goat-1","event_type":"order.sold","order":{"id":"GOAT-9001","sku":"AJ1-LOST-FOUND-10","catalog_name":"AJ1","price_cents":42500,"size":"10"}}
                """.trim().getBytes(StandardCharsets.UTF_8);
        String sig = "sha256=" + HmacSigner.hmacSha256Hex(credentials.webhookSecret(), body);
        return new SignedWebhookFixture(body, Map.of("X-Alias-Signature", sig), "GOAT-9001", "AJ1-LOST-FOUND-10");
    }
}
