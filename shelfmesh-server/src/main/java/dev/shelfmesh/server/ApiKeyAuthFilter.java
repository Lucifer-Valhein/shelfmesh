package dev.shelfmesh.server;

import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Optional;

/**
 * Constant-time API key guard for {@code /api/v1/**} management endpoints when
 * {@code shelfmesh.api.key} is configured.
 * Inbound {@code /webhooks/**} rely on marketplace cryptographic HMAC
 * verification instead.
 */
@Provider
public class ApiKeyAuthFilter implements ContainerRequestFilter {

    private final Optional<String> configuredApiKey;

    @Inject
    public ApiKeyAuthFilter(@ConfigProperty(name = "shelfmesh.api.key") Optional<String> configuredApiKey) {
        this.configuredApiKey = configuredApiKey;
    }

    @Override
    public void filter(ContainerRequestContext requestContext) {
        String key = configuredApiKey.map(String::trim).orElse("");
        if (key.isEmpty()) {
            return;
        }
        String path = requestContext.getUriInfo().getPath();
        if (!path.startsWith("/api/") && !path.startsWith("api/")) {
            return;
        }
        String provided = requestContext.getHeaderString("X-API-Key");
        if (provided == null) {
            String auth = requestContext.getHeaderString("Authorization");
            if (auth != null && auth.startsWith("Bearer ")) {
                provided = auth.substring(7).trim();
            }
        }
        if (provided == null || !MessageDigest.isEqual(
                key.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8))) {
            requestContext.abortWith(Response.status(Response.Status.UNAUTHORIZED)
                    .entity(Map.of("error", "unauthorized", "message", "Valid X-API-Key or Bearer token required"))
                    .build());
        }
    }
}
