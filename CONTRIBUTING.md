# Contributing to ShelfMesh

Contributions are welcome — especially **new marketplace adapters** (Amazon SP-API, Walmart, Whatnot, Mercari, BigCommerce, Depop, Grailed, Mercado Libre) and deeper live-sandbox coverage for existing adapters!

## Adding a New Marketplace Adapter

1. Add a new module under `shelfmesh-adapters/adapter-<name>/` depending only on `shelfmesh-core` (and `shelfmesh-adapter-tck` in `test` scope).
2. Implement `dev.shelfmesh.core.spi.MarketplaceAdapter` using injectable `HttpTransport` (defaulting to `JdkHttpTransport`).
3. Register your adapter class in:
   `src/main/resources/META-INF/services/dev.shelfmesh.core.spi.MarketplaceAdapter`
4. Extend `dev.shelfmesh.tck.MarketplaceAdapterTck` in your test suite using `StubHttpTransport` to verify OAuth refresh, listing CRUD, inventory sync/fetch, order sync, tracking push, and webhook cryptographic verification.
5. Run `mvn test` on **Java 25 LTS** and open a Pull Request!
