package dev.shelfmesh.server;

import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.storage.StorageSpi.SyncTelemetry;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.TimeUnit;

/**
 * Micrometer / Prometheus telemetry bridge exposed at {@code /q/metrics}.
 */
@ApplicationScoped
public class MicrometerSyncTelemetry implements SyncTelemetry {

    private final MeterRegistry meters;

    @Inject
    public MicrometerSyncTelemetry(MeterRegistry meters) {
        this.meters = meters;
    }

    @Override
    public void recordSyncAttempt(MarketplaceId marketplace, boolean success, long durationMs) {
        meters.counter("shelfmesh_sync_attempts_total",
                "marketplace", marketplace.slug(),
                "status", success ? "success" : "error").increment();
        meters.timer("shelfmesh_sync_duration",
                "marketplace", marketplace.slug()).record(durationMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void recordOversellBlocked(MarketplaceId marketplace, String sku) {
        meters.counter("shelfmesh_oversells_blocked_total",
                "marketplace", marketplace.slug()).increment();
    }

    @Override
    public void recordWebhookProcessed(MarketplaceId marketplace, boolean duplicate) {
        meters.counter("shelfmesh_webhooks_processed_total",
                "marketplace", marketplace.slug(),
                "duplicate", String.valueOf(duplicate)).increment();
    }

    @Override
    public void recordDriftHealed(MarketplaceId marketplace, String sku) {
        meters.counter("shelfmesh_drift_healed_total",
                "marketplace", marketplace.slug()).increment();
    }
}
