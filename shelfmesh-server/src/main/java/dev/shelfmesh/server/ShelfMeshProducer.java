package dev.shelfmesh.server;

import dev.shelfmesh.core.engine.SyncEngine;
import dev.shelfmesh.core.security.CredentialCipher;
import dev.shelfmesh.core.spi.AdapterRegistry;
import dev.shelfmesh.core.storage.StorageSpi.CacheStore;
import dev.shelfmesh.core.storage.StorageSpi.ConnectionStore;
import dev.shelfmesh.core.storage.StorageSpi.LedgerStore;
import dev.shelfmesh.core.storage.StorageSpi.OutboxStore;
import dev.shelfmesh.store.jdbc.JdbcShelfMeshStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import javax.sql.DataSource;

/**
 * Wires ShelfMesh's zero-Hibernate JDBC store (Postgres/MySQL/H2), AES-256-GCM vault,
 * Caffeine cache, and ServiceLoader marketplace adapters into Quarkus ArC DI.
 */
@ApplicationScoped
public class ShelfMeshProducer {

    private final DataSource dataSource;
    private final String encryptionKey;

    @Inject
    public ShelfMeshProducer(
            DataSource dataSource,
            @ConfigProperty(name = "shelfmesh.encryption.key") String encryptionKey
    ) {
        this.dataSource = dataSource;
        this.encryptionKey = encryptionKey;
    }

    @Produces
    @ApplicationScoped
    public AdapterRegistry adapterRegistry() {
        return new AdapterRegistry().discoverViaServiceLoader();
    }

    @Produces
    @ApplicationScoped
    public JdbcShelfMeshStore jdbcStore() {
        var store = new JdbcShelfMeshStore(dataSource, new CredentialCipher(encryptionKey));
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
    public SyncEngine syncEngine(
            AdapterRegistry registry,
            JdbcShelfMeshStore store,
            CacheStore cache
    ) {
        return new SyncEngine(registry, store, store, store, cache, 3);
    }
}
