package dev.shelfmesh.server;

import dev.shelfmesh.core.engine.SyncEngine;
import dev.shelfmesh.core.ledger.InventoryLedger;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.spi.MarketplaceException;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.HashMap;
import java.util.Map;

/**
 * Raw-byte cryptographic webhook ingress endpoint supporting all registered marketplaces.
 * On verified OrderCreated webhooks, atomically decrements the double-entry ledger and
 * fans out anti-oversell inventory updates to every other connected marketplace.
 */
@Path("/webhooks")
@RunOnVirtualThread
public class WebhookIngressResource {

    private final SyncEngine engine;

    @Inject
    public WebhookIngressResource(SyncEngine engine) {
        this.engine = engine;
    }

    @POST
    @Path("/{marketplace}/{tenantId}")
    @Consumes(MediaType.WILDCARD)
    @Produces(MediaType.APPLICATION_JSON)
    public Response receive(
            @PathParam("marketplace") String marketplaceSlug,
            @PathParam("tenantId") String tenantId,
            @Context HttpHeaders httpHeaders,
            byte[] rawBody
    ) {
        MarketplaceId id = MarketplaceId.fromSlug(marketplaceSlug);
        Map<String, String> flatHeaders = new HashMap<>();
        httpHeaders.getRequestHeaders().forEach((k, v) -> {
            if (v != null && !v.isEmpty()) flatHeaders.put(k, v.getFirst());
        });

        try {
            var result = engine.handleWebhook(tenantId, id, rawBody == null ? new byte[0] : rawBody, flatHeaders);
            return Response.ok(result).build();
        } catch (MarketplaceException.WebhookVerificationException ex) {
            return Response.status(Response.Status.UNAUTHORIZED)
                    .entity(Map.of("error", "webhook_signature_invalid", "message", ex.getMessage()))
                    .build();
        } catch (InventoryLedger.OversellException ex) {
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", "oversell_blocked", "sku", ex.sku(), "available", ex.available(), "requested", ex.requested()))
                    .build();
        }
    }
}
