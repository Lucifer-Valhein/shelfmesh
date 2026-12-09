# ShelfMesh

**Open-source Java 25 LTS + Quarkus multi-marketplace commerce sync engine** — one unified API, one atomic double-entry anti-oversell inventory ledger, and pluggable zero-lock-in adapters for **Shopify (GraphQL & REST), eBay, GOAT (Alias), StockX, Poizon (Dewu), WooCommerce, Etsy, TikTok Shop, and Whatnot**.

[![Java 25 LTS](https://img.shields.io/badge/Java-25%20LTS-ED8B00.svg)](https://adoptium.net/)
[![Quarkus 3.40](https://img.shields.io/badge/Quarkus-3.40-4695EB.svg)](https://quarkus.io/)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

---

## Why ShelfMesh?

Every inventory, WMS, ERP, POS, or consignment platform eventually hits the same wall: either pay **\$500–\$3,000+/month** for closed middleware or spend months wrestling with 8 incompatible marketplace APIs, OAuth token refreshes, HMAC webhook quirks, rate-limit bursts, and multi-channel oversell races.

ShelfMesh gives you **both**:
1. **Pure Java 25 Adapter & Store Libraries (`shelfmesh-core`, `shelfmesh-store-jdbc`, `shelfmesh-adapter-*`)** — **zero Hibernate, zero Quarkus or Spring dependencies**. Drop any adapter or JDBC store directly into Quarkus, Spring Boot, Micronaut, or plain Java 25 apps.
2. **Self-Hosted Quarkus 3.40 Gateway (`shelfmesh-server`)** — lightweight REST + OpenAPI + Webhook microservice running on Java 25 Virtual Threads + Plain JDBC (**PostgreSQL & MySQL 8+**, AES-256-GCM token vault, `FOR UPDATE SKIP LOCKED` transactional outbox, Caffeine cache, `@Scheduled` OAuth refresher & drift reconciler) so **Node, Python, Go, Ruby, or Java** inventory systems can sync every channel through one clean API.

---

## Supported Marketplaces (v0.1 — All TCK-Verified)

| Marketplace | Artifact | Auth / Signing | Webhook Verification | Capabilities |
| :--- | :--- | :--- | :--- | :--- |
| **Shopify** | `shelfmesh-adapter-shopify` | `X-Shopify-Access-Token` / OAuth | `X-Shopify-Hmac-Sha256` (Base64) | Listings, Inventory, Orders, Tracking, Webhooks |
| **eBay** | `shelfmesh-adapter-ebay` | OAuth2 Basic Refresh (`Sell API`) | `X-EBAY-SIGNATURE` (Base64) | Listings, Inventory, Orders, Tracking, Webhooks |
| **GOAT (Alias)** | `shelfmesh-adapter-goat` | OAuth2 / Bearer (`api.alias.org`) | `X-Alias-Signature` (Hex) | Listings, Inventory, Orders, Tracking, Webhooks, Bid/Ask |
| **StockX** | `shelfmesh-adapter-stockx` | OAuth2 + `x-api-key` (`API v2`) | `X-StockX-Signature` (Hex) | Listings, Inventory, Orders, Tracking, Webhooks, Bid/Ask |
| **Poizon (Dewu)** | `shelfmesh-adapter-poizon` | `app_key` + Sorted HMAC-SHA256 Sign | `X-Poizon-Signature` (Hex) | Listings, Inventory, Orders, Tracking, Webhooks, Bid/Ask |
| **WooCommerce** | `shelfmesh-adapter-woocommerce` | Consumer Key/Secret Basic (`REST v3`) | `X-WC-Webhook-Signature` (Base64) | Listings, Inventory, Orders, Tracking, Webhooks |
| **Etsy** | `shelfmesh-adapter-etsy` | OAuth2 + `x-api-key` (`Open API v3`) | `X-Etsy-Signature` (Hex) | Listings, Inventory, Orders, Tracking, Webhooks |
| **TikTok Shop** | `shelfmesh-adapter-tiktok-shop` | Canonical Path+Params+Body HMAC-SHA256 | `X-TikTok-Signature` (Hex) | Listings, Inventory, Orders, Tracking, Webhooks |
| **Whatnot** | `shelfmesh-adapter-whatnot` | OAuth2 Bearer (`seller-api/v1`) | `X-Whatnot-Signature` (Hex) | Listings, Inventory, Orders, Tracking, Webhooks |
| **Mock Sandbox** | `shelfmesh-adapter-mock` | Zero-credential local sandbox + 429 chaos | `X-ShelfMesh-Signature` (Hex) | Full Sandbox + Drift Testing |

---

## Architecture

```text
Your Inventory / WMS / ERP (Java, TypeScript, Python, Go...)
                         │
                         ▼
       ┌─────────────────────────────────────┐
       │  shelfmesh-server (Quarkus + JDK25) │  REST, Swagger UI (/q/swagger-ui),
       │  Virtual Threads + Webhook Ingress  │  Health (/q/health), Reconciler
       └─────────────────┬───────────────────┘
                         │
       ┌─────────────────▼───────────────────┐
       │   shelfmesh-core (Pure Java 25)     │
       │  • Double-Entry Anti-Oversell Ledger│  Atomic per-SKU locks + Idempotency
       │  • Virtual Thread Fan-Out SyncEngine│  ScopedValue tenant context + Retries
       │  • Frozen v1 MarketplaceAdapter SPI │  Java ServiceLoader auto-discovery
       └─────────────────┬───────────────────┘
                         │
   ┌──────┬──────┬───────┼───────┬──────┬──────┬──────┬────────┐
Shopify  eBay  GOAT   StockX  Poizon   Woo   Etsy  TikTok    Mock
```

---

## Quickstart (Java 25 LTS + Maven)

```bash
# Run full suite: core ledger concurrency tests + all 9 adapter TCKs + Quarkus E2E gateway tests
mvn test

# Run the live self-hosted gateway in dev mode (Swagger UI at http://localhost:8080/q/swagger-ui)
mvn -pl shelfmesh-server quarkus:dev
```

Or via Docker:
```bash
docker compose up --build
```

---

## Write & Verify a New Marketplace Adapter

Implement `MarketplaceAdapter` from `shelfmesh-core` (pure Java 25, zero framework imports), register it in `META-INF/services/dev.shelfmesh.core.spi.MarketplaceAdapter`, and extend `MarketplaceAdapterTck` from `shelfmesh-adapter-tck` to prove full SPI compliance automatically. See [CONTRIBUTING.md](CONTRIBUTING.md).
