package dev.shelfmesh.core.engine;

import java.util.UUID;

/**
 * Java 25 ScopedValue-backed request/sync context replacing legacy ThreadLocal cleanly across Virtual Threads.
 */
public record TenantContext(String tenantId, String correlationId) {

    public static final ScopedValue<TenantContext> CURRENT = ScopedValue.newInstance();

    public static TenantContext of(String tenantId) {
        return new TenantContext(tenantId, UUID.randomUUID().toString());
    }

    public static TenantContext currentOrDefault() {
        return CURRENT.isBound() ? CURRENT.get() : new TenantContext("default", "unbound");
    }
}
