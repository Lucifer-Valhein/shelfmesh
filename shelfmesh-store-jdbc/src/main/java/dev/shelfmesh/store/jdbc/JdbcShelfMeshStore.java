package dev.shelfmesh.store.jdbc;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.shelfmesh.core.http.JsonSupport;
import dev.shelfmesh.core.ledger.InventoryLedger;
import dev.shelfmesh.core.ledger.InventoryLedger.EntryType;
import dev.shelfmesh.core.ledger.InventoryLedger.LedgerEntry;
import dev.shelfmesh.core.ledger.InventoryLedger.StockBalance;
import dev.shelfmesh.core.model.ChannelModels.ChannelCredentials;
import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.pricing.PricingRuleEngine.ChannelPricingRule;
import dev.shelfmesh.core.security.CredentialCipher;
import dev.shelfmesh.core.storage.StorageSpi.ConnectionStore;
import dev.shelfmesh.core.storage.StorageSpi.LedgerStore;
import dev.shelfmesh.core.storage.StorageSpi.OutboundWebhookStore;
import dev.shelfmesh.core.storage.StorageSpi.OutboxStore;
import dev.shelfmesh.core.storage.StorageSpi.SkuMappingStore;

import javax.sql.DataSource;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/**
 * Zero-Hibernate, zero-reflection plain-JDBC persistence engine supporting PostgreSQL, MySQL 8+, and H2.
 *
 * Guarantees:
 * - Strict ACID anti-oversell protection via {@code SELECT ... FOR UPDATE} row locking
 * - AES-256-GCM encryption at rest for OAuth tokens &amp; webhook secrets
 * - Durable idempotent webhook deduplication
 * - Transactional outbox claiming with {@code FOR UPDATE SKIP LOCKED} on Postgres &amp; MySQL 8+
 */
public final class JdbcShelfMeshStore implements LedgerStore, ConnectionStore, OutboxStore, SkuMappingStore, OutboundWebhookStore {

    public enum Dialect {
        POSTGRESQL,
        MYSQL,
        H2;

        public static Dialect detect(DataSource ds) {
            try (Connection c = ds.getConnection()) {
                String name = c.getMetaData().getDatabaseProductName().toLowerCase();
                if (name.contains("postgres")) return POSTGRESQL;
                if (name.contains("mysql") || name.contains("mariadb")) return MYSQL;
                return H2;
            } catch (SQLException e) {
                return H2;
            }
        }
    }

    public enum TransactionMode {
        /** Standalone mode: JdbcShelfMeshStore manages setAutoCommit/commit/rollback directly. */
        LOCAL_RESOURCE,
        /** Embedded Quarkus/Spring @Transactional JTA mode: shares container-managed ACID transaction with Hibernate/Envers. */
        JTA_MANAGED
    }

    private final DataSource dataSource;
    private final CredentialCipher cipher;
    private final Dialect dialect;
    private final TransactionMode txMode;

    public JdbcShelfMeshStore(DataSource dataSource, CredentialCipher cipher) {
        this(dataSource, cipher, TransactionMode.LOCAL_RESOURCE);
    }

    public JdbcShelfMeshStore(DataSource dataSource, CredentialCipher cipher, TransactionMode txMode) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.cipher = Objects.requireNonNull(cipher);
        this.dialect = Dialect.detect(dataSource);
        this.txMode = txMode == null ? TransactionMode.LOCAL_RESOURCE : txMode;
    }

    public Dialect dialect() {
        return dialect;
    }

    public TransactionMode transactionMode() {
        return txMode;
    }

    /**
     * Idempotently initializes all 5 ShelfMesh tables across PostgreSQL, MySQL 8+, and H2.
     */
    public void initializeSchema() {
        String textType = dialect == Dialect.MYSQL ? "TEXT" : "TEXT";
        List<String> ddl = List.of(
                """
                CREATE TABLE IF NOT EXISTS shelfmesh_stock_balances (
                    tenant_id VARCHAR(128) NOT NULL,
                    sku VARCHAR(192) NOT NULL,
                    available INT NOT NULL DEFAULT 0,
                    reserved INT NOT NULL DEFAULT 0,
                    sold INT NOT NULL DEFAULT 0,
                    updated_at TIMESTAMP NOT NULL,
                    PRIMARY KEY (tenant_id, sku)
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS shelfmesh_ledger_entries (
                    entry_id VARCHAR(64) PRIMARY KEY,
                    idempotency_key VARCHAR(255) NOT NULL,
                    tenant_id VARCHAR(128) NOT NULL,
                    sku VARCHAR(192) NOT NULL,
                    entry_type VARCHAR(32) NOT NULL,
                    delta_available INT NOT NULL,
                    delta_reserved INT NOT NULL,
                    delta_sold INT NOT NULL,
                    balance_available INT NOT NULL,
                    balance_reserved INT NOT NULL,
                    balance_sold INT NOT NULL,
                    source_marketplace VARCHAR(64),
                    reference_id VARCHAR(255),
                    created_at TIMESTAMP NOT NULL,
                    CONSTRAINT uq_shelfmesh_ledger_idem UNIQUE (tenant_id, idempotency_key)
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS shelfmesh_channel_connections (
                    tenant_id VARCHAR(128) NOT NULL,
                    marketplace VARCHAR(64) NOT NULL,
                    base_url VARCHAR(512),
                    api_key VARCHAR(512),
                    api_secret %s,
                    access_token %s,
                    refresh_token %s,
                    webhook_secret %s,
                    extras_json %s,
                    updated_at TIMESTAMP NOT NULL,
                    PRIMARY KEY (tenant_id, marketplace)
                )
                """.formatted(textType, textType, textType, textType, textType),
                """
                CREATE TABLE IF NOT EXISTS shelfmesh_processed_webhooks (
                    tenant_id VARCHAR(128) NOT NULL,
                    marketplace VARCHAR(64) NOT NULL,
                    event_id VARCHAR(255) NOT NULL,
                    received_at TIMESTAMP NOT NULL,
                    PRIMARY KEY (tenant_id, marketplace, event_id)
                )
                """,
                """
                CREATE TABLE IF NOT EXISTS shelfmesh_outbox_tasks (
                    task_id VARCHAR(64) PRIMARY KEY,
                    tenant_id VARCHAR(128) NOT NULL,
                    target_marketplace VARCHAR(64) NOT NULL,
                    sku VARCHAR(192) NOT NULL,
                    target_quantity INT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    attempts INT NOT NULL DEFAULT 0,
                    max_attempts INT NOT NULL DEFAULT 5,
                    next_attempt_at TIMESTAMP NOT NULL,
                    last_error %s,
                    created_at TIMESTAMP NOT NULL
                )
                """.formatted(textType),
                """
                CREATE TABLE IF NOT EXISTS shelfmesh_sku_mappings (
                    tenant_id VARCHAR(128) NOT NULL,
                    sku VARCHAR(192) NOT NULL,
                    marketplace VARCHAR(64) NOT NULL,
                    external_listing_id VARCHAR(255),
                    external_inventory_id VARCHAR(255),
                    pricing_rule_json %s,
                    updated_at TIMESTAMP NOT NULL,
                    PRIMARY KEY (tenant_id, sku, marketplace)
                )
                """.formatted(textType),
                """
                CREATE TABLE IF NOT EXISTS shelfmesh_outbound_webhooks (
                    subscription_id VARCHAR(64) PRIMARY KEY,
                    tenant_id VARCHAR(128) NOT NULL,
                    target_url VARCHAR(1024) NOT NULL,
                    signing_secret %s NOT NULL,
                    active BOOLEAN NOT NULL DEFAULT TRUE,
                    created_at TIMESTAMP NOT NULL
                )
                """.formatted(textType)
        );

        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            for (String sql : ddl) {
                st.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize ShelfMesh JDBC schema", e);
        }
    }

    // ==================== LedgerStore ====================

    @Override
    public LedgerEntry stockIn(String tenantId, String sku, int quantity, String idempotencyKey, String referenceId) {
        if (quantity <= 0) throw new IllegalArgumentException("stockIn quantity must be > 0");
        return mutateLedger(tenantId, sku, idempotencyKey, EntryType.STOCK_IN, quantity, 0, 0, null, referenceId, false, null);
    }

    @Override
    public LedgerEntry reserve(String tenantId, String sku, int quantity, MarketplaceId channel, String idempotencyKey, String orderRef) {
        if (quantity <= 0) throw new IllegalArgumentException("reserve quantity must be > 0");
        return mutateLedger(tenantId, sku, idempotencyKey, EntryType.RESERVE, -quantity, quantity, 0, channel, orderRef, true, null);
    }

    @Override
    public LedgerEntry commitSale(String tenantId, String sku, int quantity, MarketplaceId channel, String idempotencyKey, String orderRef) {
        if (quantity <= 0) throw new IllegalArgumentException("commitSale quantity must be > 0");
        return mutateLedger(tenantId, sku, idempotencyKey, EntryType.COMMIT_SALE, -quantity, 0, quantity, channel, orderRef, true, null);
    }

    @Override
    public LedgerEntry release(String tenantId, String sku, int quantity, MarketplaceId channel, String idempotencyKey, String orderRef) {
        if (quantity <= 0) throw new IllegalArgumentException("release quantity must be > 0");
        return mutateLedger(tenantId, sku, idempotencyKey, EntryType.RELEASE, quantity, 0, -quantity, channel, orderRef, false, null);
    }

    @Override
    public LedgerEntry setAvailable(String tenantId, String sku, int newAvailable, String idempotencyKey, String reason) {
        if (newAvailable < 0) throw new IllegalArgumentException("newAvailable must be >= 0");
        return mutateLedger(tenantId, sku, idempotencyKey, EntryType.ADJUST, 0, 0, 0, null, reason, false, newAvailable);
    }

    private LedgerEntry mutateLedger(
            String tenantId, String sku, String idempotencyKey, EntryType type,
            int deltaAvail, int deltaRes, int deltaSold,
            MarketplaceId channel, String referenceId, boolean guardOversell, Integer absoluteAvailable
    ) {
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(sku);
        Objects.requireNonNull(idempotencyKey);

        try (Connection conn = dataSource.getConnection()) {
            boolean manageTx = txMode == TransactionMode.LOCAL_RESOURCE;
            if (manageTx) conn.setAutoCommit(false);
            try {
                // 1. Check idempotency inside transaction
                LedgerEntry existing = findEntryByIdempotency(conn, tenantId, idempotencyKey);
                if (existing != null) {
                    if (manageTx) conn.commit();
                    return existing;
                }

                // 2. Ensure balance row exists & acquire exclusive row lock (SELECT ... FOR UPDATE)
                ensureBalanceRowExists(conn, tenantId, sku);

                int curAvail;
                int curRes;
                int curSold;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT available, reserved, sold FROM shelfmesh_stock_balances WHERE tenant_id = ? AND sku = ? FOR UPDATE")) {
                    ps.setString(1, tenantId);
                    ps.setString(2, sku);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new IllegalStateException("Balance row vanished for " + sku);
                        }
                        curAvail = rs.getInt(1);
                        curRes = rs.getInt(2);
                        curSold = rs.getInt(3);
                    }
                }

                // Re-check idempotency after acquiring row lock in case a concurrent TX just committed it
                existing = findEntryByIdempotency(conn, tenantId, idempotencyKey);
                if (existing != null) {
                    if (manageTx) conn.commit();
                    return existing;
                }

                int actualDeltaAvail = absoluteAvailable != null ? (absoluteAvailable - curAvail) : deltaAvail;
                if (guardOversell && (curAvail + actualDeltaAvail) < 0) {
                    if (manageTx) conn.rollback();
                    throw new InventoryLedger.OversellException(sku, -actualDeltaAvail, curAvail);
                }

                int nextAvail = Math.max(0, curAvail + actualDeltaAvail);
                int nextRes = Math.max(0, curRes + deltaRes);
                int nextSold = Math.max(0, curSold + deltaSold);
                Instant now = Instant.now();

                try (PreparedStatement upd = conn.prepareStatement(
                        "UPDATE shelfmesh_stock_balances SET available = ?, reserved = ?, sold = ?, updated_at = ? WHERE tenant_id = ? AND sku = ?")) {
                    upd.setInt(1, nextAvail);
                    upd.setInt(2, nextRes);
                    upd.setInt(3, nextSold);
                    upd.setTimestamp(4, Timestamp.from(now));
                    upd.setString(5, tenantId);
                    upd.setString(6, sku);
                    upd.executeUpdate();
                }

                String entryId = UUID.randomUUID().toString();
                try (PreparedStatement ins = conn.prepareStatement(
                        """
                        INSERT INTO shelfmesh_ledger_entries
                        (entry_id, idempotency_key, tenant_id, sku, entry_type,
                         delta_available, delta_reserved, delta_sold,
                         balance_available, balance_reserved, balance_sold,
                         source_marketplace, reference_id, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    ins.setString(1, entryId);
                    ins.setString(2, idempotencyKey);
                    ins.setString(3, tenantId);
                    ins.setString(4, sku);
                    ins.setString(5, type.name());
                    ins.setInt(6, actualDeltaAvail);
                    ins.setInt(7, deltaRes);
                    ins.setInt(8, deltaSold);
                    ins.setInt(9, nextAvail);
                    ins.setInt(10, nextRes);
                    ins.setInt(11, nextSold);
                    ins.setString(12, channel == null ? null : channel.slug());
                    ins.setString(13, referenceId);
                    ins.setTimestamp(14, Timestamp.from(now));
                    ins.executeUpdate();
                }

                if (manageTx) conn.commit();
                return new LedgerEntry(
                        entryId, idempotencyKey, tenantId, sku, type,
                        actualDeltaAvail, deltaRes, deltaSold,
                        nextAvail, nextRes, nextSold, channel, referenceId, now
                );
            } catch (RuntimeException ex) {
                if (manageTx) safeRollback(conn);
                throw ex;
            } catch (SQLException ex) {
                if (manageTx) safeRollback(conn);
                throw new IllegalStateException("JDBC ledger transaction failed: " + ex.getMessage(), ex);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JDBC connection failed: " + e.getMessage(), e);
        }
    }

    private void ensureBalanceRowExists(Connection conn, String tenantId, String sku) throws SQLException {
        // Check existence first (JTA-safe: avoids savepoints on JTA-enlisted connections where savepoints may be disallowed)
        try (PreparedStatement check = conn.prepareStatement(
                "SELECT 1 FROM shelfmesh_stock_balances WHERE tenant_id = ? AND sku = ?")) {
            check.setString(1, tenantId);
            check.setString(2, sku);
            try (ResultSet rs = check.executeQuery()) {
                if (rs.next()) return;
            }
        }
        String insertSql = switch (dialect) {
            case POSTGRESQL -> "INSERT INTO shelfmesh_stock_balances (tenant_id, sku, available, reserved, sold, updated_at) VALUES (?, ?, 0, 0, 0, ?) ON CONFLICT (tenant_id, sku) DO NOTHING";
            case MYSQL -> "INSERT IGNORE INTO shelfmesh_stock_balances (tenant_id, sku, available, reserved, sold, updated_at) VALUES (?, ?, 0, 0, 0, ?)";
            case H2 -> "MERGE INTO shelfmesh_stock_balances (tenant_id, sku, available, reserved, sold, updated_at) KEY (tenant_id, sku) VALUES (?, ?, 0, 0, 0, ?)";
        };
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setString(1, tenantId);
            ps.setString(2, sku);
            ps.setTimestamp(3, Timestamp.from(Instant.now()));
            ps.executeUpdate();
        }
    }

    private LedgerEntry findEntryByIdempotency(Connection conn, String tenantId, String idemKey) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT entry_id, idempotency_key, tenant_id, sku, entry_type, delta_available, delta_reserved, delta_sold, " +
                        "balance_available, balance_reserved, balance_sold, source_marketplace, reference_id, created_at " +
                        "FROM shelfmesh_ledger_entries WHERE tenant_id = ? AND idempotency_key = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, idemKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapLedgerEntry(rs) : null;
            }
        }
    }

    private static LedgerEntry mapLedgerEntry(ResultSet rs) throws SQLException {
        String mp = rs.getString("source_marketplace");
        return new LedgerEntry(
                rs.getString("entry_id"),
                rs.getString("idempotency_key"),
                rs.getString("tenant_id"),
                rs.getString("sku"),
                EntryType.valueOf(rs.getString("entry_type")),
                rs.getInt("delta_available"),
                rs.getInt("delta_reserved"),
                rs.getInt("delta_sold"),
                rs.getInt("balance_available"),
                rs.getInt("balance_reserved"),
                rs.getInt("balance_sold"),
                mp == null ? null : MarketplaceId.fromSlug(mp),
                rs.getString("reference_id"),
                rs.getTimestamp("created_at").toInstant()
        );
    }

    @Override
    public StockBalance balance(String tenantId, String sku) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT available, reserved, sold, updated_at FROM shelfmesh_stock_balances WHERE tenant_id = ? AND sku = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, sku);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new StockBalance(tenantId, sku, rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getTimestamp(4).toInstant());
                }
                return new StockBalance(tenantId, sku, 0, 0, 0, Instant.now());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to fetch stock balance", e);
        }
    }

    @Override
    public List<StockBalance> listBalances(String tenantId) {
        List<StockBalance> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT sku, available, reserved, sold, updated_at FROM shelfmesh_stock_balances WHERE tenant_id = ? ORDER BY sku")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new StockBalance(tenantId, rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getTimestamp(5).toInstant()));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list balances", e);
        }
        return out;
    }

    @Override
    public List<LedgerEntry> history(String tenantId, String sku) {
        List<LedgerEntry> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT entry_id, idempotency_key, tenant_id, sku, entry_type, delta_available, delta_reserved, delta_sold, " +
                             "balance_available, balance_reserved, balance_sold, source_marketplace, reference_id, created_at " +
                             "FROM shelfmesh_ledger_entries WHERE tenant_id = ? AND sku = ? ORDER BY created_at ASC")) {
            ps.setString(1, tenantId);
            ps.setString(2, sku);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(mapLedgerEntry(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to fetch ledger history", e);
        }
        return out;
    }

    // ==================== ConnectionStore (AES-256-GCM encrypted at rest) ====================

    @Override
    public void saveConnection(ChannelCredentials creds) {
        String extrasJson = JsonSupport.toJson(creds.extras());
        Instant now = Instant.now();
        try (Connection c = dataSource.getConnection()) {
            boolean manageTx = txMode == TransactionMode.LOCAL_RESOURCE;
            if (manageTx) c.setAutoCommit(false);
            try {
                try (PreparedStatement del = c.prepareStatement(
                        "DELETE FROM shelfmesh_channel_connections WHERE tenant_id = ? AND marketplace = ?")) {
                    del.setString(1, creds.tenantId());
                    del.setString(2, creds.marketplace().slug());
                    del.executeUpdate();
                }
                try (PreparedStatement ins = c.prepareStatement(
                        """
                        INSERT INTO shelfmesh_channel_connections
                        (tenant_id, marketplace, base_url, api_key, api_secret, access_token, refresh_token, webhook_secret, extras_json, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    ins.setString(1, creds.tenantId());
                    ins.setString(2, creds.marketplace().slug());
                    ins.setString(3, creds.baseUrl());
                    ins.setString(4, creds.apiKey());
                    ins.setString(5, cipher.encrypt(creds.apiSecret()));
                    ins.setString(6, cipher.encrypt(creds.accessToken()));
                    ins.setString(7, cipher.encrypt(creds.refreshToken()));
                    ins.setString(8, cipher.encrypt(creds.webhookSecret()));
                    ins.setString(9, extrasJson);
                    ins.setTimestamp(10, Timestamp.from(now));
                    ins.executeUpdate();
                }
                if (manageTx) c.commit();
            } catch (SQLException ex) {
                if (manageTx) safeRollback(c);
                throw ex;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save encrypted channel credentials", e);
        }
    }

    @Override
    public Optional<ChannelCredentials> findConnection(String tenantId, MarketplaceId marketplace) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT tenant_id, marketplace, base_url, api_key, api_secret, access_token, refresh_token, webhook_secret, extras_json " +
                             "FROM shelfmesh_channel_connections WHERE tenant_id = ? AND marketplace = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, marketplace.slug());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapCredentials(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load channel credentials", e);
        }
    }

    @Override
    public Map<MarketplaceId, ChannelCredentials> listConnections(String tenantId) {
        Map<MarketplaceId, ChannelCredentials> map = new EnumMap<>(MarketplaceId.class);
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT tenant_id, marketplace, base_url, api_key, api_secret, access_token, refresh_token, webhook_secret, extras_json " +
                             "FROM shelfmesh_channel_connections WHERE tenant_id = ?")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ChannelCredentials creds = mapCredentials(rs);
                    map.put(creds.marketplace(), creds);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list tenant connections", e);
        }
        return map;
    }

    @Override
    public Set<String> listTenantIds() {
        Set<String> ids = new LinkedHashSet<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT DISTINCT tenant_id FROM shelfmesh_channel_connections");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) ids.add(rs.getString(1));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list tenant IDs", e);
        }
        return ids;
    }

    @Override
    public boolean recordWebhookIfNew(String tenantId, MarketplaceId marketplace, String eventId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO shelfmesh_processed_webhooks (tenant_id, marketplace, event_id, received_at) VALUES (?, ?, ?, ?)")) {
            ps.setString(1, tenantId);
            ps.setString(2, marketplace.slug());
            ps.setString(3, eventId);
            ps.setTimestamp(4, Timestamp.from(Instant.now()));
            ps.executeUpdate();
            return true;
        } catch (SQLException duplicate) {
            return false;
        }
    }

    private ChannelCredentials mapCredentials(ResultSet rs) throws SQLException {
        String extrasRaw = rs.getString("extras_json");
        Map<String, String> extras = Map.of();
        if (extrasRaw != null && !extrasRaw.isBlank()) {
            try {
                extras = JsonSupport.mapper().readValue(extrasRaw, new TypeReference<>() {});
            } catch (Exception ignored) {}
        }
        return new ChannelCredentials(
                rs.getString("tenant_id"),
                MarketplaceId.fromSlug(rs.getString("marketplace")),
                rs.getString("base_url"),
                rs.getString("api_key"),
                cipher.decrypt(rs.getString("api_secret")),
                cipher.decrypt(rs.getString("access_token")),
                cipher.decrypt(rs.getString("refresh_token")),
                cipher.decrypt(rs.getString("webhook_secret")),
                extras
        );
    }

    // ==================== OutboxStore (FOR UPDATE SKIP LOCKED) ====================

    @Override
    public OutboxTask enqueueInventorySync(String tenantId, MarketplaceId targetMarketplace, String sku, int targetQuantity, int maxAttempts) {
        String id = UUID.randomUUID().toString();
        Instant now = Instant.now();
        int max = Math.max(1, maxAttempts);
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     """
                     INSERT INTO shelfmesh_outbox_tasks
                     (task_id, tenant_id, target_marketplace, sku, target_quantity, status, attempts, max_attempts, next_attempt_at, last_error, created_at)
                     VALUES (?, ?, ?, ?, ?, 'PENDING', 0, ?, ?, NULL, ?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            ps.setString(3, targetMarketplace.slug());
            ps.setString(4, sku);
            ps.setInt(5, targetQuantity);
            ps.setInt(6, max);
            ps.setTimestamp(7, Timestamp.from(now));
            ps.setTimestamp(8, Timestamp.from(now));
            ps.executeUpdate();
            return new OutboxTask(id, tenantId, targetMarketplace, sku, targetQuantity, Status.PENDING, 0, max, now, null, now);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to enqueue outbox task", e);
        }
    }

    @Override
    public List<OutboxTask> claimPending(int batchSize, Instant now) {
        String lockClause = (dialect == Dialect.POSTGRESQL || dialect == Dialect.MYSQL)
                ? " FOR UPDATE SKIP LOCKED"
                : " FOR UPDATE";
        String selectSql = "SELECT task_id, tenant_id, target_marketplace, sku, target_quantity, status, attempts, max_attempts, next_attempt_at, last_error, created_at " +
                "FROM shelfmesh_outbox_tasks WHERE status = 'PENDING' AND next_attempt_at <= ? ORDER BY created_at ASC LIMIT ?" + lockClause;

        List<OutboxTask> claimed = new ArrayList<>();
        try (Connection c = dataSource.getConnection()) {
            boolean manageTx = txMode == TransactionMode.LOCAL_RESOURCE;
            if (manageTx) c.setAutoCommit(false);
            try {
                try (PreparedStatement ps = c.prepareStatement(selectSql)) {
                    ps.setTimestamp(1, Timestamp.from(now));
                    ps.setInt(2, Math.max(1, batchSize));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            OutboxTask t = mapOutbox(rs);
                            claimed.add(new OutboxTask(
                                    t.taskId(), t.tenantId(), t.targetMarketplace(), t.sku(), t.targetQuantity(),
                                    Status.IN_PROGRESS, t.attempts() + 1, t.maxAttempts(), t.nextAttemptAt(), t.lastError(), t.createdAt()
                            ));
                        }
                    }
                }
                try (PreparedStatement upd = c.prepareStatement(
                        "UPDATE shelfmesh_outbox_tasks SET status = 'IN_PROGRESS', attempts = attempts + 1 WHERE task_id = ?")) {
                    for (OutboxTask t : claimed) {
                        upd.setString(1, t.taskId());
                        upd.addBatch();
                    }
                    upd.executeBatch();
                }
                if (manageTx) c.commit();
            } catch (SQLException ex) {
                if (manageTx) safeRollback(c);
                throw ex;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to claim outbox tasks", e);
        }
        return claimed;
    }

    @Override
    public void markCompleted(String taskId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE shelfmesh_outbox_tasks SET status = 'COMPLETED', last_error = NULL WHERE task_id = ?")) {
            ps.setString(1, taskId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark outbox task completed", e);
        }
    }

    @Override
    public void markRetryOrDeadLetter(String taskId, String errorMessage, Instant nextAttemptAt) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     """
                     UPDATE shelfmesh_outbox_tasks
                     SET status = CASE WHEN attempts >= max_attempts THEN 'DEAD_LETTER' ELSE 'PENDING' END,
                         last_error = ?, next_attempt_at = ?
                     WHERE task_id = ?
                     """)) {
            ps.setString(1, errorMessage);
            ps.setTimestamp(2, Timestamp.from(nextAttemptAt));
            ps.setString(3, taskId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update outbox retry/dead-letter status", e);
        }
    }

    @Override
    public boolean replayTask(String taskId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE shelfmesh_outbox_tasks SET status = 'PENDING', attempts = 0, last_error = NULL, next_attempt_at = ? WHERE task_id = ?")) {
            ps.setTimestamp(1, Timestamp.from(Instant.now()));
            ps.setString(2, taskId);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to replay outbox task", e);
        }
    }

    @Override
    public List<OutboxTask> listByStatus(Status status) {
        List<OutboxTask> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT task_id, tenant_id, target_marketplace, sku, target_quantity, status, attempts, max_attempts, next_attempt_at, last_error, created_at " +
                             "FROM shelfmesh_outbox_tasks WHERE status = ? ORDER BY created_at ASC")) {
            ps.setString(1, status.name());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(mapOutbox(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list outbox tasks", e);
        }
        return out;
    }

    // ==================== SkuMappingStore ====================

    @Override
    public void saveMapping(SkuMapping mapping) {
        String ruleJson = mapping.pricingRule() == null ? null : JsonSupport.toJson(mapping.pricingRule());
        Instant now = mapping.updatedAt() == null ? Instant.now() : mapping.updatedAt();
        try (Connection c = dataSource.getConnection()) {
            boolean manageTx = txMode == TransactionMode.LOCAL_RESOURCE;
            if (manageTx) c.setAutoCommit(false);
            try {
                try (PreparedStatement del = c.prepareStatement(
                        "DELETE FROM shelfmesh_sku_mappings WHERE tenant_id = ? AND sku = ? AND marketplace = ?")) {
                    del.setString(1, mapping.tenantId());
                    del.setString(2, mapping.sku());
                    del.setString(3, mapping.marketplace().slug());
                    del.executeUpdate();
                }
                try (PreparedStatement ins = c.prepareStatement(
                        """
                        INSERT INTO shelfmesh_sku_mappings
                        (tenant_id, sku, marketplace, external_listing_id, external_inventory_id, pricing_rule_json, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    ins.setString(1, mapping.tenantId());
                    ins.setString(2, mapping.sku());
                    ins.setString(3, mapping.marketplace().slug());
                    ins.setString(4, mapping.externalListingId());
                    ins.setString(5, mapping.externalInventoryId());
                    ins.setString(6, ruleJson);
                    ins.setTimestamp(7, Timestamp.from(now));
                    ins.executeUpdate();
                }
                if (manageTx) c.commit();
            } catch (SQLException ex) {
                if (manageTx) safeRollback(c);
                throw ex;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save SKU mapping", e);
        }
    }

    @Override
    public Optional<SkuMapping> findMapping(String tenantId, String sku, MarketplaceId marketplace) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT tenant_id, sku, marketplace, external_listing_id, external_inventory_id, pricing_rule_json, updated_at " +
                             "FROM shelfmesh_sku_mappings WHERE tenant_id = ? AND sku = ? AND marketplace = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, sku);
            ps.setString(3, marketplace.slug());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapSkuMapping(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to find SKU mapping", e);
        }
    }

    @Override
    public List<SkuMapping> listMappingsForSku(String tenantId, String sku) {
        List<SkuMapping> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT tenant_id, sku, marketplace, external_listing_id, external_inventory_id, pricing_rule_json, updated_at " +
                             "FROM shelfmesh_sku_mappings WHERE tenant_id = ? AND sku = ? ORDER BY marketplace")) {
            ps.setString(1, tenantId);
            ps.setString(2, sku);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(mapSkuMapping(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list SKU mappings", e);
        }
        return out;
    }

    @Override
    public List<SkuMapping> listAllMappings(String tenantId) {
        List<SkuMapping> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT tenant_id, sku, marketplace, external_listing_id, external_inventory_id, pricing_rule_json, updated_at " +
                             "FROM shelfmesh_sku_mappings WHERE tenant_id = ? ORDER BY sku, marketplace")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(mapSkuMapping(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list all SKU mappings", e);
        }
        return out;
    }

    private static SkuMapping mapSkuMapping(ResultSet rs) throws SQLException {
        String ruleJson = rs.getString("pricing_rule_json");
        ChannelPricingRule rule = null;
        if (ruleJson != null && !ruleJson.isBlank()) {
            try {
                rule = JsonSupport.mapper().readValue(ruleJson, ChannelPricingRule.class);
            } catch (Exception ignored) {}
        }
        return new SkuMapping(
                rs.getString("tenant_id"),
                rs.getString("sku"),
                MarketplaceId.fromSlug(rs.getString("marketplace")),
                rs.getString("external_listing_id"),
                rs.getString("external_inventory_id"),
                rule,
                rs.getTimestamp("updated_at").toInstant()
        );
    }

    // ==================== OutboundWebhookStore (AES-256-GCM encrypted secrets) ====================

    @Override
    public OutboundSubscription saveSubscription(String tenantId, String targetUrl, String signingSecret) {
        String id = UUID.randomUUID().toString();
        Instant now = Instant.now();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     """
                     INSERT INTO shelfmesh_outbound_webhooks
                     (subscription_id, tenant_id, target_url, signing_secret, active, created_at)
                     VALUES (?, ?, ?, ?, TRUE, ?)
                     """)) {
            ps.setString(1, id);
            ps.setString(2, tenantId);
            ps.setString(3, targetUrl);
            ps.setString(4, cipher.encrypt(signingSecret));
            ps.setTimestamp(5, Timestamp.from(now));
            ps.executeUpdate();
            return new OutboundSubscription(id, tenantId, targetUrl, signingSecret, true, now);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save outbound webhook subscription", e);
        }
    }

    @Override
    public List<OutboundSubscription> listSubscriptions(String tenantId) {
        List<OutboundSubscription> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT subscription_id, tenant_id, target_url, signing_secret, active, created_at " +
                             "FROM shelfmesh_outbound_webhooks WHERE tenant_id = ? ORDER BY created_at ASC")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new OutboundSubscription(
                            rs.getString("subscription_id"),
                            rs.getString("tenant_id"),
                            rs.getString("target_url"),
                            cipher.decrypt(rs.getString("signing_secret")),
                            rs.getBoolean("active"),
                            rs.getTimestamp("created_at").toInstant()
                    ));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list outbound webhook subscriptions", e);
        }
        return out;
    }

    @Override
    public void deleteSubscription(String tenantId, String subscriptionId) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "DELETE FROM shelfmesh_outbound_webhooks WHERE tenant_id = ? AND subscription_id = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, subscriptionId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete outbound webhook subscription", e);
        }
    }

    private static OutboxTask mapOutbox(ResultSet rs) throws SQLException {
        return new OutboxTask(
                rs.getString("task_id"),
                rs.getString("tenant_id"),
                MarketplaceId.fromSlug(rs.getString("target_marketplace")),
                rs.getString("sku"),
                rs.getInt("target_quantity"),
                Status.valueOf(rs.getString("status")),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                rs.getTimestamp("next_attempt_at").toInstant(),
                rs.getString("last_error"),
                rs.getTimestamp("created_at").toInstant()
        );
    }

    private static void safeRollback(Connection conn) {
        try { conn.rollback(); } catch (SQLException ignored) {}
    }
}

