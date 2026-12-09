package dev.shelfmesh.server;

import dev.shelfmesh.core.engine.SyncEngine;
import io.quarkus.scheduler.Scheduled;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Production background workers running on Java 25 Virtual Threads:
 * 1. Durable Transactional Outbox worker (retries failed cross-channel
 * inventory syncs)
 * 2. Proactive OAuth2 token refresher (prevents eBay/StockX/Etsy/TikTok 401
 * expirations)
 * 3. Periodic cross-marketplace drift reconciler (catches &amp; heals missed
 * webhooks)
 */
@ApplicationScoped
public class ShelfMeshBackgroundJobs {

    private static final Logger LOG = Logger.getLogger(ShelfMeshBackgroundJobs.class);

    private final SyncEngine engine;

    @Inject
    public ShelfMeshBackgroundJobs(SyncEngine engine) {
        this.engine = engine;
    }

    @Scheduled(every = "{shelfmesh.outbox.interval}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    @RunOnVirtualThread
    void drainOutbox() {
        var summary = engine.processOutboxBatch(50);
        if (summary.claimed() > 0) {
            LOG.infof("[ShelfMesh Outbox] claimed=%d succeeded=%d retried=%d",
                    summary.claimed(), summary.succeeded(), summary.retriedOrDeadLettered());
        }
    }

    @Scheduled(every = "{shelfmesh.oauth.refresh.interval}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    @RunOnVirtualThread
    void refreshOAuthTokens() {
        int count = engine.refreshAllOAuthTokens();
        if (count > 0) {
            LOG.infof("[ShelfMesh OAuth] Proactively refreshed %d channel tokens", count);
        }
    }

    @Scheduled(every = "{shelfmesh.reconcile.interval}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    @RunOnVirtualThread
    void reconcileInventoryDrift() {
        var drifts = engine.reconcileAllTenants(true);
        if (!drifts.isEmpty()) {
            LOG.warnf("[ShelfMesh Reconciler] Detected and healed %d stock drift(s)", drifts.size());
        }
    }
}
