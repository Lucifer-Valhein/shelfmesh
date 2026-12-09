-- ShelfMesh v0.4.0 Flyway Migration (MySQL 8+)
CREATE TABLE IF NOT EXISTS shelfmesh_stock_balances (
    tenant_id VARCHAR(128) NOT NULL,
    sku VARCHAR(192) NOT NULL,
    available INT NOT NULL DEFAULT 0,
    reserved INT NOT NULL DEFAULT 0,
    sold INT NOT NULL DEFAULT 0,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (tenant_id, sku)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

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
    created_at DATETIME(3) NOT NULL,
    UNIQUE KEY uq_shelfmesh_ledger_idem (tenant_id, idempotency_key),
    KEY idx_shelfmesh_ledger_sku (tenant_id, sku, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS shelfmesh_channel_connections (
    tenant_id VARCHAR(128) NOT NULL,
    marketplace VARCHAR(64) NOT NULL,
    base_url VARCHAR(512),
    api_key VARCHAR(512),
    api_secret TEXT,
    access_token TEXT,
    refresh_token TEXT,
    webhook_secret TEXT,
    extras_json TEXT,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (tenant_id, marketplace)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS shelfmesh_processed_webhooks (
    tenant_id VARCHAR(128) NOT NULL,
    marketplace VARCHAR(64) NOT NULL,
    event_id VARCHAR(255) NOT NULL,
    received_at DATETIME(3) NOT NULL,
    PRIMARY KEY (tenant_id, marketplace, event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS shelfmesh_outbox_tasks (
    task_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    target_marketplace VARCHAR(64) NOT NULL,
    sku VARCHAR(192) NOT NULL,
    target_quantity INT NOT NULL,
    status VARCHAR(32) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 5,
    next_attempt_at DATETIME(3) NOT NULL,
    last_error TEXT,
    created_at DATETIME(3) NOT NULL,
    KEY idx_shelfmesh_outbox_poll (status, next_attempt_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS shelfmesh_sku_mappings (
    tenant_id VARCHAR(128) NOT NULL,
    sku VARCHAR(192) NOT NULL,
    marketplace VARCHAR(64) NOT NULL,
    external_listing_id VARCHAR(255),
    external_inventory_id VARCHAR(255),
    pricing_rule_json TEXT,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (tenant_id, sku, marketplace)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS shelfmesh_outbound_webhooks (
    subscription_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    target_url VARCHAR(1024) NOT NULL,
    signing_secret TEXT NOT NULL,
    active TINYINT(1) NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
