package dev.shelfmesh.server;

import dev.shelfmesh.core.engine.SyncEngine;
import dev.shelfmesh.core.http.HmacSigner;
import dev.shelfmesh.core.ledger.InventoryLedger;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.ChannelModels.RateLimitPolicy;
import dev.shelfmesh.core.model.Listing;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.pricing.PricingRuleEngine.ChannelPricingRule;
import dev.shelfmesh.core.spi.AdapterRegistry;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.core.storage.StorageSpi.LedgerStore;
import dev.shelfmesh.core.storage.StorageSpi.OutboundWebhookStore;
import dev.shelfmesh.core.storage.StorageSpi.OutboxStore;
import dev.shelfmesh.core.storage.StorageSpi.SkuMappingStore;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Unified Multi-Marketplace Commerce REST API running on Java 25 Virtual Threads.
 */
@Path("/api/v1")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RunOnVirtualThread
public class CommerceGatewayResource {

    private final AdapterRegistry registry;
    private final SyncEngine engine;
    private final LedgerStore ledger;
    private final OutboxStore outbox;
    private final SkuMappingStore skuMappings;
    private final OutboundWebhookStore outboundWebhooks;

    @Inject
    public CommerceGatewayResource(
            AdapterRegistry registry,
            SyncEngine engine,
            LedgerStore ledger,
            OutboxStore outbox,
            SkuMappingStore skuMappings,
            OutboundWebhookStore outboundWebhooks
    ) {
        this.registry = registry;
        this.engine = engine;
        this.ledger = ledger;
        this.outbox = outbox;
        this.skuMappings = skuMappings;
        this.outboundWebhooks = outboundWebhooks;
    }

    public record MarketplaceInfo(
            String slug,
            String displayName,
            Set<MarketplaceAdapter.AdapterCapability> capabilities,
            RateLimitPolicy rateLimitPolicy
    ) {}

    public record ConnectChannelRequest(
            String marketplace,
            String baseUrl,
            String apiKey,
            String apiSecret,
            String accessToken,
            String refreshToken,
            String webhookSecret,
            Map<String, String> extras
    ) {}

    public record StockInRequest(int quantity, String idempotencyKey, String referenceId, boolean fanOut) {}

    public record PublishListingRequest(Listing listing, List<String> channels) {}

    public record ReconcileRequest(List<String> skus, boolean autoHeal) {}

    public record UpsertSkuMappingRequest(
            String sku,
            String marketplace,
            String externalListingId,
            String externalInventoryId,
            BigDecimal markupPercent,
            BigDecimal fixedOffset,
            BigDecimal minFloorPrice,
            boolean roundTo99Cents
    ) {}

    public record OutboundWebhookRequest(String targetUrl, String signingSecret) {}

    public record SimulateSaleRequest(String sku, int quantity, double price) {}

    @GET
    @Path("/marketplaces")
    public List<MarketplaceInfo> listMarketplaces() {
        return registry.all().stream()
                .sorted(Comparator.comparing(a -> a.marketplaceId().slug()))
                .map(a -> new MarketplaceInfo(
                        a.marketplaceId().slug(),
                        a.marketplaceId().displayName(),
                        a.capabilities(),
                        a.rateLimitPolicy()
                ))
                .toList();
    }

    @POST
    @Path("/tenants/{tenantId}/channels")
    public Response connectChannel(@PathParam("tenantId") String tenantId, ConnectChannelRequest req) {
        MarketplaceId id = MarketplaceId.fromSlug(req.marketplace());
        registry.require(id);
        ChannelCredentials creds = new ChannelCredentials(
                tenantId, id, req.baseUrl(), req.apiKey(), req.apiSecret(),
                req.accessToken(), req.refreshToken(), req.webhookSecret(), req.extras()
        );
        engine.connectChannel(creds);
        return Response.status(Response.Status.CREATED)
                .entity(Map.of("tenantId", tenantId, "marketplace", id.slug(), "connected", true))
                .build();
    }

    @GET
    @Path("/tenants/{tenantId}/inventory")
    public List<InventoryLedger.StockBalance> listInventory(@PathParam("tenantId") String tenantId) {
        return ledger.listBalances(tenantId);
    }

    @GET
    @Path("/tenants/{tenantId}/inventory/{sku}/ledger")
    public List<InventoryLedger.LedgerEntry> skuLedgerHistory(
            @PathParam("tenantId") String tenantId,
            @PathParam("sku") String sku
    ) {
        return ledger.history(tenantId, sku);
    }

    @POST
    @Path("/tenants/{tenantId}/inventory/{sku}/stock-in")
    public Map<String, Object> stockIn(
            @PathParam("tenantId") String tenantId,
            @PathParam("sku") String sku,
            StockInRequest req
    ) {
        String idem = (req.idempotencyKey() == null || req.idempotencyKey().isBlank())
                ? UUID.randomUUID().toString()
                : req.idempotencyKey();
        var entry = ledger.stockIn(tenantId, sku, req.quantity(), idem, req.referenceId());
        var fanOut = req.fanOut() ? engine.fanOutInventory(tenantId, sku, null) : null;
        return Map.of(
                "entry", entry,
                "balance", ledger.balance(tenantId, sku),
                "fanOut", fanOut == null ? Map.of("skipped", true) : fanOut
        );
    }

    @POST
    @Path("/tenants/{tenantId}/listings/publish")
    public List<Listing> publishListing(
            @PathParam("tenantId") String tenantId,
            PublishListingRequest req
    ) {
        List<MarketplaceId> targets = req.channels().stream().map(MarketplaceId::fromSlug).toList();
        return engine.publishListing(tenantId, req.listing(), targets);
    }

    @PUT
    @Path("/tenants/{tenantId}/sku-mappings")
    public SkuMappingStore.SkuMapping upsertSkuMapping(
            @PathParam("tenantId") String tenantId,
            UpsertSkuMappingRequest req
    ) {
        MarketplaceId id = MarketplaceId.fromSlug(req.marketplace());
        ChannelPricingRule rule = (req.markupPercent() != null || req.fixedOffset() != null || req.minFloorPrice() != null || req.roundTo99Cents())
                ? new ChannelPricingRule(id, req.markupPercent(), req.fixedOffset(), req.minFloorPrice(), req.roundTo99Cents())
                : null;
        var mapping = new SkuMappingStore.SkuMapping(
                tenantId, req.sku(), id, req.externalListingId(), req.externalInventoryId(), rule, Instant.now());
        skuMappings.saveMapping(mapping);
        return mapping;
    }

    @GET
    @Path("/tenants/{tenantId}/sku-mappings")
    public List<SkuMappingStore.SkuMapping> listSkuMappings(@PathParam("tenantId") String tenantId) {
        return skuMappings.listAllMappings(tenantId);
    }

    @POST
    @Path("/tenants/{tenantId}/webhooks/outbound")
    public Response registerOutboundWebhook(
            @PathParam("tenantId") String tenantId,
            OutboundWebhookRequest req
    ) {
        var sub = outboundWebhooks.saveSubscription(tenantId, req.targetUrl(), req.signingSecret());
        return Response.status(Response.Status.CREATED).entity(Map.of(
                "subscriptionId", sub.subscriptionId(),
                "tenantId", sub.tenantId(),
                "targetUrl", sub.targetUrl(),
                "active", sub.active()
        )).build();
    }

    @GET
    @Path("/tenants/{tenantId}/webhooks/outbound")
    public List<Map<String, Object>> listOutboundWebhooks(@PathParam("tenantId") String tenantId) {
        return outboundWebhooks.listSubscriptions(tenantId).stream()
                .map(s -> Map.<String, Object>of(
                        "subscriptionId", s.subscriptionId(),
                        "targetUrl", s.targetUrl(),
                        "active", s.active(),
                        "createdAt", s.createdAt()
                )).toList();
    }

    @DELETE
    @Path("/tenants/{tenantId}/webhooks/outbound/{subId}")
    public Response deleteOutboundWebhook(@PathParam("tenantId") String tenantId, @PathParam("subId") String subId) {
        outboundWebhooks.deleteSubscription(tenantId, subId);
        return Response.noContent().build();
    }

    @POST
    @Path("/tenants/{tenantId}/reconcile")
    public List<SyncEngine.DriftItem> reconcile(
            @PathParam("tenantId") String tenantId,
            ReconcileRequest req
    ) {
        return engine.reconcileDrift(tenantId, req.skus(), req.autoHeal());
    }

    @GET
    @Path("/outbox")
    public List<OutboxStore.OutboxTask> listOutbox(@QueryParam("status") @DefaultValue("PENDING") String status) {
        return outbox.listByStatus(OutboxStore.Status.valueOf(status.toUpperCase()));
    }

    @POST
    @Path("/outbox/process")
    @Consumes(MediaType.WILDCARD)
    public SyncEngine.OutboxRunSummary processOutboxNow(@QueryParam("batchSize") @DefaultValue("50") int batchSize) {
        return engine.processOutboxBatch(batchSize);
    }

    @POST
    @Path("/outbox/{taskId}/replay")
    @Consumes(MediaType.WILDCARD)
    public Response replayDeadLetter(@PathParam("taskId") String taskId) {
        boolean replayed = outbox.replayTask(taskId);
        return replayed
                ? Response.ok(Map.of("taskId", taskId, "replayed", true)).build()
                : Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", "task_not_found")).build();
    }

    /**
     * Convenience Mock Sandbox simulator used by the built-in Live Ops Console to demonstrate
     * HMAC-verified webhook ingestion + atomic anti-oversell protection in one click.
     */
    @POST
    @Path("/tenants/{tenantId}/sandbox/simulate-sale")
    public Response simulateSandboxSale(@PathParam("tenantId") String tenantId, SimulateSaleRequest req) {
        String secret = engine.connections().findConnection(tenantId, MarketplaceId.MOCK)
                .map(ChannelCredentials::webhookSecret)
                .orElseGet(() -> {
                    String s = "sandbox-demo-secret";
                    engine.connectChannel(new ChannelCredentials(tenantId, MarketplaceId.MOCK, null, null, null, null, null, s, Map.of()));
                    return s;
                });
        String evtId = "sim-" + UUID.randomUUID().toString().substring(0, 8);
        String orderId = "SIM-ORD-" + evtId;
        int qty = Math.max(1, req.quantity());
        double price = req.price() <= 0 ? 250.00 : req.price();
        byte[] body = ("{\"eventId\":\"" + evtId + "\",\"type\":\"order.created\",\"orderId\":\"" + orderId
                + "\",\"sku\":\"" + req.sku() + "\",\"quantity\":" + qty + ",\"price\":" + price + "}")
                .getBytes(StandardCharsets.UTF_8);
        String sig = "sha256=" + HmacSigner.hmacSha256Hex(secret, body);
        try {
            var res = engine.handleWebhook(tenantId, MarketplaceId.MOCK, body, Map.of("X-ShelfMesh-Signature", sig));
            return Response.ok(res).build();
        } catch (InventoryLedger.OversellException ex) {
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", "oversell_blocked", "sku", ex.sku(), "available", ex.available(), "requested", ex.requested()))
                    .build();
        }
    }
}
