package dev.shelfmesh.adapter.etsy;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.tck.MarketplaceAdapterTck;
import dev.shelfmesh.tck.StubHttpTransport;

import java.nio.charset.StandardCharsets;
import java.util.Map;

class EtsyAdapterTckTest extends MarketplaceAdapterTck {

    @Override
    protected MarketplaceAdapter createAdapter() {
        var transport = new StubHttpTransport(req -> {
            if (req.url().contains("/public/oauth/token")) {
                return StubHttpTransport.okJson("""
                        {"access_token":"etsy-tok-99","refresh_token":"etsy-ref","expires_in":3600}
                        """);
            }
            if (req.url().endsWith("/listings") && req.method().equals("POST")) {
                return StubHttpTransport.okJson("""
                        {"listing_id":880011}
                        """);
            }
            if (req.url().endsWith("/inventory") && req.method().equals("GET")) {
                return StubHttpTransport.okJson("""
                        {"products":[{"sku":"AJ1-LOST-FOUND-10","offerings":[{"quantity":4,"is_enabled":true}]}]}
                        """);
            }
            if (req.url().contains("/receipts?min_created=")) {
                return StubHttpTransport.okJson("""
                        {"results":[{"receipt_id":66001,"name":"Jamie Etsy","grandtotal":{"amount":42500,"divisor":100,"currency_code":"USD"},"transactions":[{"transaction_id":1,"sku":"AJ1-LOST-FOUND-10","title":"AJ1","quantity":1,"price":{"amount":42500,"divisor":100}}]}]}
                        """);
            }
            return StubHttpTransport.okJson("{}");
        });
        return new EtsyAdapter(transport);
    }

    @Override
    protected ChannelCredentials sampleCredentials() {
        return new ChannelCredentials("tenant-1", MarketplaceId.ETSY, "https://openapi.etsy.com/v3",
                "etsy-api-key", "etsy-secret", "etsy-access", "etsy-refresh", "etsy_wh_secret", Map.of("shopId", "55555"));
    }

    @Override
    protected SignedWebhookFixture sampleOrderWebhook(ChannelCredentials credentials) {
        byte[] body = """
                {"event_id":"evt-etsy-1","event_type":"receipt.created","receipt":{"receipt_id":66001,"name":"Jamie","grandtotal":{"amount":42500,"divisor":100,"currency_code":"USD"},"transactions":[{"transaction_id":1,"sku":"AJ1-LOST-FOUND-10","title":"AJ1","quantity":1,"price":{"amount":42500,"divisor":100}}]}}
                """.trim().getBytes(StandardCharsets.UTF_8);
        String sig = "sha256=" + HmacSigner.hmacSha256Hex(credentials.webhookSecret(), body);
        return new SignedWebhookFixture(body, Map.of("X-Etsy-Signature", sig), "66001", "AJ1-LOST-FOUND-10");
    }
}
