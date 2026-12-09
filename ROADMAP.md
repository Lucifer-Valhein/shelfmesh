# ShelfMesh Roadmap

## v0.2 (Shipped)
- [x] Pure Java 25 LTS core SPI (`shelfmesh-core`), sealed `WebhookEvent` / `MarketplaceException`, `ScopedValue` tenant context, and Virtual-Thread parallel fan-out
- [x] Atomic double-entry anti-oversell ledger (`InventoryLedger` + zero-Hibernate plain-JDBC `JdbcShelfMeshStore` for PostgreSQL & MySQL 8+)
- [x] AES-256-GCM credential encryption at rest (`CredentialCipher`)
- [x] Durable transactional outbox (`FOR UPDATE SKIP LOCKED`) + `@Scheduled` outbox retry worker, OAuth auto-refresher, and drift reconciler
- [x] Bounded Caffeine `CacheStore` + optional API key protection (`X-API-Key` / `Bearer`)
- [x] 9 TCK-verified adapters: Shopify, eBay, GOAT (Alias), StockX, Poizon (Dewu), WooCommerce, Etsy, TikTok Shop, Mock Sandbox
- [x] Quarkus 3.40.2 self-hosted gateway + OpenAPI/Swagger UI + Docker Compose (PostgreSQL 17)

## v0.3 (Next)
- [ ] Optional `shelfmesh-cache-redis` adapter for multi-replica distributed rate-limit counters & shared cache
- [ ] Optional `shelfmesh-store-mongo` community adapter (`findOneAndUpdate` atomic document ledger)
- [ ] OAuth2 browser consent redirect & callback endpoints (`/oauth/{marketplace}/authorize` & `/callback`)
- [ ] GraalVM 25 native-image release binaries in GitHub Releases

## v0.4 — Ecosystem Growth
- [ ] Amazon SP-API adapter
- [ ] Walmart Marketplace adapter
- [ ] Whatnot & Mercari adapters
- [ ] OpenTelemetry metrics & distributed tracing exporter

