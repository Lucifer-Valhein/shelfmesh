package dev.shelfmesh.adapter.ebay;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.tck.MarketplaceAdapterTck;
import dev.shelfmesh.tck.StubHttpTransport;

import java.nio.charset.StandardCharsets;
import java.util.Map;

class EbayAdapterTckTest extends MarketplaceAdapterTck {

    @Override
    protected MarketplaceAdapter createAdapter() {
        var transport = new StubHttpTransport(req -> {
            if (req.url().contains("/identity/v1/oauth2/token")) {
                return StubHttpTransport.okJson("""
                        {"access_token":"v^1.1#ebay-token","expires_in":7200,"token_type":"User Access Token"}
                        """);
            }
            if (req.url().endsWith("/sell/inventory/v1/offer")) {
                return StubHttpTransport.okJson("""
                        {"offerId":"EBAY-OFFER-88"}
                        """);
            }
            if (req.url().contains("/sell/inventory/v1/inventory_item/") && req.method().equals("GET")) {
                return StubHttpTransport.okJson("""
                        {"sku":"AJ1-LOST-FOUND-10","availability":{"shipToLocationAvailability":{"quantity":4}}}
                        """);
            }
            if (req.url().contains("/sell/fulfillment/v1/order") && req.method().equals("GET")) {
                return StubHttpTransport.okJson("""
                        {"orders":[{"orderId":"12-34567-89012","pricingSummary":{"total":{"value":"425.00","currency":"USD"}},"buyer":{"username":"sneakerhead99"},"lineItems":[{"lineItemId":"li-1","sku":"AJ1-LOST-FOUND-10","title":"AJ1","quantity":1,"lineItemCost":{"value":"425.00","currency":"USD"}}]}]}
                        """);
            }
            return StubHttpTransport.okJson("{}");
        });
        return new EbayAdapter(transport);
    }

    @Override
    protected ChannelCredentials sampleCredentials() {
        return new ChannelCredentials("tenant-1", MarketplaceId.EBAY, "https://api.sandbox.ebay.com",
                "ebay-app-id", "ebay-cert-id", "ebay-access-token", "ebay-refresh-token", "ebay-wh-secret", Map.of());
    }

    @Override
    protected SignedWebhookFixture sampleOrderWebhook(ChannelCredentials credentials) {
        byte[] body = """
                {"metadata":{"topic":"ORDER_CONFIRMATION"},"notification":{"notificationId":"ebay-evt-1","data":{"orderId":"12-34567-89012","pricingSummary":{"total":{"value":"425.00","currency":"USD"}},"lineItems":[{"lineItemId":"li-1","sku":"AJ1-LOST-FOUND-10","title":"AJ1","quantity":1,"lineItemCost":{"value":"425.00"}}]}}}
                """.trim().getBytes(StandardCharsets.UTF_8);
        String sig = HmacSigner.hmacSha256Base64(credentials.webhookSecret(), body);
        return new SignedWebhookFixture(body, Map.of("X-EBAY-SIGNATURE", sig), "12-34567-89012", "AJ1-LOST-FOUND-10");
    }
}
