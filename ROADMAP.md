# ShelfMesh Roadmap

## v0.3 (Shipped — Production-Grade Platform)
- [x] Pure Java 25 LTS core SPI (`shelfmesh-core`), sealed `WebhookEvent` / `MarketplaceException`, `ScopedValue` tenant context, and Virtual-Thread parallel fan-out
- [x] Zero-Hibernate Plain-JDBC store (`shelfmesh-store-jdbc`) for **PostgreSQL** & **MySQL 8+**: ACID `SELECT ... FOR UPDATE` anti-oversell ledger, AES-256-GCM encrypted token vault, durable webhook dedup, and `FOR UPDATE SKIP LOCKED` transactional outbox + DLQ replay API
- [x] First-class 1-to-N **SKU Mapping Vault** (`shelfmesh_sku_mappings`) + exact `BigDecimal` **Fee-Aware Channel Pricing Rules** (markup %, offset, `.99` rounding, margin floor)
- [x] **Proactive Token-Bucket Rate Limiter** (`ChannelRateLimiter`) honoring every marketplace's `RateLimitPolicy` before sending requests
- [x] Turnkey **OAuth2 Authorize & Callback** endpoints (`/oauth/{marketplace}/authorize`, `/callback`) with stateless HMAC CSRF `state` verification
- [x] Signed **Outbound ERP Webhook Dispatcher** (`X-ShelfMesh-Signature`) pushing normalized orders from all 9 marketplaces to external ERPs/WMS
- [x] **Prometheus / Micrometer Metrics** (`/q/metrics`) + embedded **Live Ops Console UI** (`/`) with 1-click sandbox anti-oversell demo
- [x] 9 TCK-verified adapters: Shopify, eBay, GOAT (Alias), StockX, Poizon (Dewu), WooCommerce, Etsy, TikTok Shop, Mock Sandbox
- [x] Automated GitHub Container Registry (`ghcr.io/lucifer-valhein/shelfmesh`) Docker releases

## v0.4 (Next)
- [ ] Optional `shelfmesh-cache-redis` module for multi-replica distributed rate-limit buckets & shared cache
- [ ] Amazon SP-API & Walmart Marketplace official adapters
- [ ] GraalVM 25 native-image Linux/macOS binary releases
- [ ] Whatnot, Mercari, and BigCommerce community adapters
