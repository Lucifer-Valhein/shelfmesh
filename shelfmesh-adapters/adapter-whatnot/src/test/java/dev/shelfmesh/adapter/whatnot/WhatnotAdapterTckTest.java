package dev.shelfmesh.adapter.whatnot;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.tck.MarketplaceAdapterTck;
import dev.shelfmesh.tck.StubHttpTransport;

import java.nio.charset.StandardCharsets;
import java.util.Map;

class WhatnotAdapterTckTest extends MarketplaceAdapterTck {

    @Override
    protected MarketplaceAdapter createAdapter() {
        var transport = new StubHttpTransport(req -> {
            if (req.url().contains("/oauth/token")) {
                return StubHttpTransport.okJson("""
                        {"access_token":"wn-live-tok","refresh_token":"wn-ref","expires_in":3600}
                        """);
            }
            if (req.url().endsWith("/listings") && req.method().equals("POST")) {
                return StubHttpTransport.okJson("""
                        {"id":"WN-LST-301"}
                        """);
            }
            if (req.url().endsWith("/inventory") && req.method().equals("GET")) {
                return StubHttpTransport.okJson("""
                        {"sku":"AJ1-LOST-FOUND-10","quantity":4}
                        """);
            }
            if (req.url().contains("/orders?since=")) {
                return StubHttpTransport.okJson("""
                        {"orders":[{"id":"WN-ORD-991","sku":"AJ1-LOST-FOUND-10","title":"AJ1","quantity":1,"total_cents":42500,"currency":"USD","buyer_username":"livebuyer1"}]}
                        """);
            }
            return StubHttpTransport.okJson("{}");
        });
        return new WhatnotAdapter(transport);
    }

    @Override
    protected ChannelCredentials sampleCredentials() {
        return new ChannelCredentials("tenant-1", MarketplaceId.WHATNOT, "https://api.whatnot.com/seller-api/v1",
                "wn-client-id", "wn-client-secret", "wn-access", "wn-refresh", "wn_wh_secret", Map.of());
    }

    @Override
    protected SignedWebhookFixture sampleOrderWebhook(ChannelCredentials credentials) {
        byte[] body = """
                {"event_id":"evt-wn-1","event_type":"order.created","order":{"id":"WN-ORD-991","sku":"AJ1-LOST-FOUND-10","title":"AJ1","quantity":1,"total_cents":42500,"currency":"USD"}}
                """.trim().getBytes(StandardCharsets.UTF_8);
        String sig = "sha256=" + HmacSigner.hmacSha256Hex(credentials.webhookSecret(), body);
        return new SignedWebhookFixture(body, Map.of("X-Whatnot-Signature", sig), "WN-ORD-991", "AJ1-LOST-FOUND-10");
    }
}
