package dev.shelfmesh.server;

import dev.shelfmesh.core.engine.SyncEngine;
import dev.shelfmesh.core.ledger.InventoryLedger;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.ChannelModels.RateLimitPolicy;
import dev.shelfmesh.core.model.Listing;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.AdapterRegistry;
import dev.shelfmesh.core.spi.MarketplaceAdapter;
import dev.shelfmesh.core.storage.StorageSpi.LedgerStore;
import dev.shelfmesh.core.storage.StorageSpi.OutboxStore;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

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

    @Inject
    public CommerceGatewayResource(
            AdapterRegistry registry,
            SyncEngine engine,
            LedgerStore ledger,
            OutboxStore outbox
    ) {
        this.registry = registry;
        this.engine = engine;
        this.ledger = ledger;
        this.outbox = outbox;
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
}
