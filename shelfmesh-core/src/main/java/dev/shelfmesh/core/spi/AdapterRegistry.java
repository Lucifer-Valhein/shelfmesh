package dev.shelfmesh.core.spi;

import dev.shelfmesh.core.model.MarketplaceId;

import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Discovers and manages {@link MarketplaceAdapter} implementations via Java SPI ({@link ServiceLoader})
 * or explicit programmatic registration.
 */
public final class AdapterRegistry {
    private final Map<MarketplaceId, MarketplaceAdapter> adapters = new EnumMap<>(MarketplaceId.class);

    public AdapterRegistry register(MarketplaceAdapter adapter) {
        adapters.put(adapter.marketplaceId(), adapter);
        return this;
    }

    public AdapterRegistry discoverViaServiceLoader() {
        ServiceLoader.load(MarketplaceAdapter.class).forEach(this::register);
        return this;
    }

    public Optional<MarketplaceAdapter> find(MarketplaceId id) {
        return Optional.ofNullable(adapters.get(id));
    }

    public MarketplaceAdapter require(MarketplaceId id) {
        MarketplaceAdapter adapter = adapters.get(id);
        if (adapter == null) {
            throw new IllegalStateException("No MarketplaceAdapter registered for: " + id.slug());
        }
        return adapter;
    }

    public Collection<MarketplaceAdapter> all() {
        return Collections.unmodifiableCollection(adapters.values());
    }
}
