package dev.shelfmesh.server;

import dev.shelfmesh.core.spi.AdapterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

/**
 * MicroProfile Readiness probe reporting loaded marketplace adapters.
 */
@Readiness
@ApplicationScoped
public class ShelfMeshHealthCheck implements HealthCheck {

    private final AdapterRegistry registry;

    @Inject
    public ShelfMeshHealthCheck(AdapterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public HealthCheckResponse call() {
        return HealthCheckResponse.named("shelfmesh-adapters")
                .status(!registry.all().isEmpty())
                .withData("adaptersLoaded", registry.all().size())
                .build();
    }
}
