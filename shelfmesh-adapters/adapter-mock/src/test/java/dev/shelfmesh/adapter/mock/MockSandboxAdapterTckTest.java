package dev.shelfmesh.adapter.mock;

import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.tck.MarketplaceAdapterTck;

import java.nio.charset.StandardCharsets;
import java.util.Map;

class MockSandboxAdapterTckTest extends MarketplaceAdapterTck {

    @Override
    protected MarketplaceAdapter createAdapter() {
        return new MockSandboxAdapter();
    }

    @Override
    protected ChannelCredentials sampleCredentials() {
        return new ChannelCredentials("tenant-1", MarketplaceId.MOCK, "https://sandbox.shelfmesh.dev",
                "mock-key", "mock-secret", "mock-access", "mock-refresh", "whsec_mock_123", Map.of());
    }

    @Override
    protected SignedWebhookFixture sampleOrderWebhook(ChannelCredentials credentials) {
        byte[] body = """
                {"eventId":"evt-mock-1","type":"order.created","orderId":"MOCK-ORD-42","sku":"AJ1-LOST-FOUND-10","quantity":1,"price":425.00}
                """.trim().getBytes(StandardCharsets.UTF_8);
        String sig = "sha256=" + HmacSigner.hmacSha256Hex(credentials.webhookSecret(), body);
        return new SignedWebhookFixture(body, Map.of("X-ShelfMesh-Signature", sig), "MOCK-ORD-42", "AJ1-LOST-FOUND-10");
    }
}
