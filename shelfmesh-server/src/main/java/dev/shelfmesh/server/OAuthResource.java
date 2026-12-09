package dev.shelfmesh.server;

import dev.shelfmesh.core.engine.SyncEngine;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.oauth.OAuthFlowBuilder;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.HashMap;
import java.util.Map;

/**
 * Turnkey OAuth2 consent-flow endpoints ({@code /oauth/{marketplace}/authorize} and {@code /callback})
 * with HMAC-signed stateless CSRF state verification.
 */
@Path("/oauth")
@Produces(MediaType.APPLICATION_JSON)
@RunOnVirtualThread
public class OAuthResource {

    private final OAuthFlowBuilder oauthFlow;
    private final SyncEngine engine;

    @Inject
    public OAuthResource(OAuthFlowBuilder oauthFlow, SyncEngine engine) {
        this.oauthFlow = oauthFlow;
        this.engine = engine;
    }

    @GET
    @Path("/{marketplace}/authorize")
    public OAuthFlowBuilder.AuthorizationIntent authorize(
            @PathParam("marketplace") String marketplaceSlug,
            @QueryParam("tenantId") @DefaultValue("default") String tenantId,
            @QueryParam("clientId") @DefaultValue("") String clientId,
            @QueryParam("redirectUri") @DefaultValue("http://localhost:8080/oauth/callback") String redirectUri,
            @QueryParam("shopDomain") String shopDomain,
            @QueryParam("storeUrl") String storeUrl
    ) {
        MarketplaceId id = MarketplaceId.fromSlug(marketplaceSlug);
        Map<String, String> extras = new HashMap<>();
        if (shopDomain != null && !shopDomain.isBlank()) extras.put("shopDomain", shopDomain);
        if (storeUrl != null && !storeUrl.isBlank()) extras.put("storeUrl", storeUrl);
        return oauthFlow.buildAuthorizeUrl(id, tenantId, clientId, redirectUri, extras);
    }

    @GET
    @Path("/{marketplace}/callback")
    public Response callback(
            @PathParam("marketplace") String marketplaceSlug,
            @QueryParam("code") String code,
            @QueryParam("state") String state,
            @QueryParam("shop") String shop
    ) {
        MarketplaceId id = MarketplaceId.fromSlug(marketplaceSlug);
        try {
            String tenantId = oauthFlow.verifyState(state, id);
            if (code == null || code.isBlank()) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(Map.of("error", "missing_code", "message", "OAuth authorization code is required"))
                        .build();
            }
            Map<String, String> extras = new HashMap<>();
            extras.put("authCode", code);
            if (shop != null && !shop.isBlank()) extras.put("shopDomain", shop);

            var existing = engine.connections().findConnection(tenantId, id);
            if (existing.isPresent()) {
                var c = existing.get();
                var mergedExtras = new HashMap<>(c.extras());
                mergedExtras.putAll(extras);
                engine.connectChannel(new ChannelCredentials(
                        tenantId, id, c.baseUrl(), c.apiKey(), c.apiSecret(),
                        c.accessToken(), c.refreshToken(), c.webhookSecret(), mergedExtras
                ));
            }
            return Response.ok(Map.of(
                    "connected", true,
                    "tenantId", tenantId,
                    "marketplace", id.slug(),
                    "stateVerified", true
            )).build();
        } catch (IllegalArgumentException ex) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "invalid_oauth_state", "message", ex.getMessage()))
                    .build();
        }
    }
}
