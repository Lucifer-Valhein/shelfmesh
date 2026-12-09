package dev.shelfmesh.adapter.poizon;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.tck.MarketplaceAdapterTck;
import dev.shelfmesh.tck.StubHttpTransport;

import java.nio.charset.StandardCharsets;
import java.util.Map;

class PoizonAdapterTckTest extends MarketplaceAdapterTck {

    @Override
    protected MarketplaceAdapter createAdapter() {
        var transport = new StubHttpTransport(req -> {
            if (req.url().contains("/oauth/token/refresh")) {
                return StubHttpTransport.okJson("""
                        {"code":200,"data":{"access_token":"pz-live-tok","refresh_token":"pz-ref","expires_in":7200}}
                        """);
            }
            if (req.url().endsWith("/normal-bidding")) {
                return StubHttpTransport.okJson("""
                        {"code":200,"data":{"bidding_no":"PZ-BID-5501"}}
                        """);
            }
            if (req.url().endsWith("/query")) {
                return StubHttpTransport.okJson("""
                        {"code":200,"data":{"merchant_sku_code":"AJ1-LOST-FOUND-10","qty":4}}
                        """);
            }
            if (req.url().endsWith("/intl-order/list")) {
                return StubHttpTransport.okJson("""
                        {"code":200,"data":{"list":[{"order_no":"PZ-ORD-8821","merchant_sku_code":"AJ1-LOST-FOUND-10","title":"AJ1","price":425.00,"currency":"USD","qty":1}]}}
                        """);
            }
            return StubHttpTransport.okJson("""
                    {"code":200,"data":{}}
                    """);
        });
        return new PoizonAdapter(transport);
    }

    @Override
    protected ChannelCredentials sampleCredentials() {
        return new ChannelCredentials("tenant-1", MarketplaceId.POIZON, "https://open.poizon.com",
                "pz-app-key", "pz-app-secret", "pz-access-token", "pz-refresh-token", "pz_wh_secret", Map.of());
    }

    @Override
    protected SignedWebhookFixture sampleOrderWebhook(ChannelCredentials credentials) {
        byte[] body = """
                {"msg_id":"evt-pz-1","event_type":"ORDER_CREATED","data":{"order_no":"PZ-ORD-8821","merchant_sku_code":"AJ1-LOST-FOUND-10","title":"AJ1","price":425.00,"currency":"USD","qty":1}}
                """.trim().getBytes(StandardCharsets.UTF_8);
        String sig = HmacSigner.hmacSha256Hex(credentials.webhookSecret(), body);
        return new SignedWebhookFixture(body, Map.of("X-Poizon-Signature", sig), "PZ-ORD-8821", "AJ1-LOST-FOUND-10");
    }
}
