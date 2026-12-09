package dev.shelfmesh.server;

import dev.shelfmesh.core.engine.SyncEngine;
import dev.shelfmesh.core.oauth.OAuthFlowBuilder;
import dev.shelfmesh.core.pricing.PricingRuleEngine;
import dev.shelfmesh.core.ratelimit.TokenBucketRateLimiter;
import dev.shelfmesh.core.ratelimit.TokenBucketRateLimiter.ChannelRateLimiter;
import dev.shelfmesh.core.security.CredentialCipher;
import dev.shelfmesh.core.spi.AdapterRegistry;
import dev.shelfmesh.core.storage.StorageSpi.CacheStore;
import dev.shelfmesh.core.storage.StorageSpi.SyncTelemetry;
import dev.shelfmesh.core.webhook.OutboundWebhookDispatcher;
import dev.shelfmesh.store.jdbc.JdbcShelfMeshStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import javax.sql.DataSource;

/**
 * Wires ShelfMesh's zero-Hibernate JDBC store (Postgres/MySQL/H2), AES-256-GCM vault,
 * Caffeine cache, proactive token-bucket rate limiter, fee-aware pricing engine, OAuth builder,
 * outbound ERP webhook dispatcher, and Micrometer telemetry into Quarkus ArC DI.
 */
@ApplicationScoped
public class ShelfMeshProducer {

    private final DataSource dataSource;
    private final String encryptionKey;
    private final String txMode;

    @Inject
    public ShelfMeshProducer(
            DataSource dataSource,
            @ConfigProperty(name = "shelfmesh.encryption.key") String encryptionKey,
            @ConfigProperty(name = "shelfmesh.jdbc.tx-mode", defaultValue = "LOCAL_RESOURCE") String txMode
    ) {
        this.dataSource = dataSource;
        this.encryptionKey = encryptionKey;
        this.txMode = txMode;
    }

    @Produces
    @ApplicationScoped
    public AdapterRegistry adapterRegistry() {
        return new AdapterRegistry().discoverViaServiceLoader();
    }

    @Produces
    @ApplicationScoped
    public JdbcShelfMeshStore jdbcStore() {
        var mode = JdbcShelfMeshStore.TransactionMode.valueOf(txMode.trim().toUpperCase());
        var store = new JdbcShelfMeshStore(dataSource, new CredentialCipher(encryptionKey), mode);
        store.initializeSchema();
        return store;
    }

    @Produces
    @ApplicationScoped
    public CacheStore cacheStore() {
        return new CaffeineCacheStore(50_000);
    }

    @Produces
    @ApplicationScoped
    public ChannelRateLimiter rateLimiter() {
        return new TokenBucketRateLimiter.InMemoryTokenBucketLimiter();
    }

    @Produces
    @ApplicationScoped
    public PricingRuleEngine pricingRuleEngine() {
        return new PricingRuleEngine();
    }

    @Produces
    @ApplicationScoped
    public OutboundWebhookDispatcher outboundWebhookDispatcher() {
        return new OutboundWebhookDispatcher();
    }

    @Produces
    @ApplicationScoped
    public OAuthFlowBuilder oauthFlowBuilder() {
        return new OAuthFlowBuilder(encryptionKey);
    }

    @Produces
    @ApplicationScoped
    public SyncEngine syncEngine(
            AdapterRegistry registry,
            JdbcShelfMeshStore store,
            CacheStore cache,
            ChannelRateLimiter rateLimiter,
            PricingRuleEngine pricingEngine,
            OutboundWebhookDispatcher outboundDispatcher,
            SyncTelemetry telemetry
    ) {
        return new SyncEngine(
                registry, store, store, store, store, store,
                cache, rateLimiter, pricingEngine, outboundDispatcher, telemetry, 3
        );
    }
}
