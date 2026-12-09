-- ShelfMesh v0.4.0 Flyway Migration (PostgreSQL)
CREATE TABLE IF NOT EXISTS shelfmesh_stock_balances (
    tenant_id VARCHAR(128) NOT NULL,
    sku VARCHAR(192) NOT NULL,
    available INT NOT NULL DEFAULT 0,
    reserved INT NOT NULL DEFAULT 0,
    sold INT NOT NULL DEFAULT 0,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id, sku)
);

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
);
CREATE INDEX IF NOT EXISTS idx_shelfmesh_ledger_sku ON shelfmesh_ledger_entries (tenant_id, sku, created_at);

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
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id, marketplace)
);

CREATE TABLE IF NOT EXISTS shelfmesh_processed_webhooks (
    tenant_id VARCHAR(128) NOT NULL,
    marketplace VARCHAR(64) NOT NULL,
    event_id VARCHAR(255) NOT NULL,
    received_at TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id, marketplace, event_id)
);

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
    last_error TEXT,
    created_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_shelfmesh_outbox_poll ON shelfmesh_outbox_tasks (status, next_attempt_at);

CREATE TABLE IF NOT EXISTS shelfmesh_sku_mappings (
    tenant_id VARCHAR(128) NOT NULL,
    sku VARCHAR(192) NOT NULL,
    marketplace VARCHAR(64) NOT NULL,
    external_listing_id VARCHAR(255),
    external_inventory_id VARCHAR(255),
    pricing_rule_json TEXT,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id, sku, marketplace)
);

CREATE TABLE IF NOT EXISTS shelfmesh_outbound_webhooks (
    subscription_id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    target_url VARCHAR(1024) NOT NULL,
    signing_secret TEXT NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL
);
