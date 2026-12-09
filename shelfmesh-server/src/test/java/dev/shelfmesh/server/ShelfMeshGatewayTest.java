package dev.shelfmesh.server;

import dev.shelfmesh.core.http.HmacSigner;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class ShelfMeshGatewayTest {

    @Test
    void listsAllTenRegisteredMarketplaceAdapters() {
        given()
                .when().get("/api/v1/marketplaces")
                .then()
                .statusCode(200)
                .body("size()", equalTo(10))
                .body("slug", hasItems(
                        "mock", "shopify", "ebay", "goat", "stockx",
                        "poizon", "woocommerce", "etsy", "tiktok-shop", "whatnot"
                ));
    }

    @Test
    void endToEndAntiOversellStockInWebhookVerificationAndDeduplication() {
        String tenant = "acme-sneakers";
        String secret = "whsec_e2e_secret_99";

        // 1. Connect mock sandbox channel
        given()
                .contentType("application/json")
                .body("""
                        {"marketplace":"mock","webhookSecret":"whsec_e2e_secret_99"}
                        """)
                .when().post("/api/v1/tenants/" + tenant + "/channels")
                .then()
                .statusCode(201)
                .body("connected", is(true));

        // 2. Stock-in 1 unit of AJ1
        given()
                .contentType("application/json")
                .body("""
                        {"quantity":1,"idempotencyKey":"init-aj1-1","referenceId":"PO-100","fanOut":true}
                        """)
                .when().post("/api/v1/tenants/" + tenant + "/inventory/AJ1-BRED-10/stock-in")
                .then()
                .statusCode(200)
                .body("balance.available", equalTo(1));

        // 3. Reject unsigned / tampered webhook with 401
        byte[] payload = """
                {"eventId":"evt-e2e-1","type":"order.created","orderId":"ORD-E2E-1","sku":"AJ1-BRED-10","quantity":1,"price":500.00}
                """.trim().getBytes(StandardCharsets.UTF_8);

        given()
                .contentType("application/json")
                .header("X-ShelfMesh-Signature", "sha256=deadbeef")
                .body(payload)
                .when().post("/webhooks/mock/" + tenant)
                .then()
                .statusCode(401)
                .body("error", equalTo("webhook_signature_invalid"));

        // 4. Process valid HMAC-signed order webhook -> decrements available to 0, sold to 1
        String validSig = "sha256=" + HmacSigner.hmacSha256Hex(secret, payload);
        given()
                .contentType("application/json")
                .header("X-ShelfMesh-Signature", validSig)
                .body(payload)
                .when().post("/webhooks/mock/" + tenant)
                .then()
                .statusCode(200)
                .body("accepted", is(true))
                .body("duplicate", is(false));

        // 5. Replay same webhook -> idempotently deduplicated
        given()
                .contentType("application/json")
                .header("X-ShelfMesh-Signature", validSig)
                .body(payload)
                .when().post("/webhooks/mock/" + tenant)
                .then()
                .statusCode(200)
                .body("duplicate", is(true));

        // 6. Competing new order for same SKU -> 409 Oversell Blocked!
        byte[] competing = """
                {"eventId":"evt-e2e-2","type":"order.created","orderId":"ORD-E2E-2","sku":"AJ1-BRED-10","quantity":1,"price":500.00}
                """.trim().getBytes(StandardCharsets.UTF_8);
        String competingSig = "sha256=" + HmacSigner.hmacSha256Hex(secret, competing);
        given()
                .contentType("application/json")
                .header("X-ShelfMesh-Signature", competingSig)
                .body(competing)
                .when().post("/webhooks/mock/" + tenant)
                .then()
                .statusCode(409)
                .body("error", equalTo("oversell_blocked"))
                .body("available", equalTo(0));

        // 7. Health, Outbox, Live Ops Console, Prometheus Metrics & OpenAPI probes are up
        given().when().get("/q/health/ready").then().statusCode(200).body("status", equalTo("UP"));
        given().when().get("/api/v1/outbox").then().statusCode(200);
        given().when().post("/api/v1/outbox/process").then().statusCode(200).body("claimed", equalTo(0));
        given().when().get("/q/openapi").then().statusCode(200);
        given().when().get("/").then().statusCode(200).body(containsString("ShelfMesh Ops Console"));
        given().when().get("/q/metrics").then().statusCode(200)
                .body(containsString("shelfmesh_oversells_blocked_total"))
                .body(containsString("shelfmesh_webhooks_processed_total"));

        // 8. SKU Mapping + Channel Fee Pricing Rule persistence
        given()
                .contentType("application/json")
                .body("""
                        {"sku":"AJ1-BRED-10","marketplace":"ebay","externalListingId":"EBAY-OFF-1","externalInventoryId":"INV-1","markupPercent":13.0,"fixedOffset":2.00,"minFloorPrice":400.00,"roundTo99Cents":true}
                        """)
                .when().put("/api/v1/tenants/" + tenant + "/sku-mappings")
                .then().statusCode(200).body("externalListingId", equalTo("EBAY-OFF-1"));

        given().when().get("/api/v1/tenants/" + tenant + "/sku-mappings")
                .then().statusCode(200).body("size()", greaterThanOrEqualTo(1));

        // 9. Outbound ERP Webhook subscription lifecycle
        String subId = given()
                .contentType("application/json")
                .body("""
                        {"targetUrl":"https://erp.example.com/shelfmesh","signingSecret":"erp_sec_99"}
                        """)
                .when().post("/api/v1/tenants/" + tenant + "/webhooks/outbound")
                .then().statusCode(201).extract().path("subscriptionId");
        given().when().get("/api/v1/tenants/" + tenant + "/webhooks/outbound")
                .then().statusCode(200).body("size()", equalTo(1));
        given().when().delete("/api/v1/tenants/" + tenant + "/webhooks/outbound/" + subId)
                .then().statusCode(204);

        // 10. OAuth2 Authorize + CSRF State Callback verification
        String oauthState = given()
                .queryParam("tenantId", tenant)
                .queryParam("clientId", "sh-app-1")
                .queryParam("shopDomain", "acme.myshopify.com")
                .when().get("/oauth/shopify/authorize")
                .then().statusCode(200)
                .body("authorizeUrl", containsString("acme.myshopify.com/admin/oauth/authorize"))
                .extract().path("state");

        given().queryParam("code", "auth_code_123").queryParam("state", oauthState)
                .when().get("/oauth/shopify/callback")
                .then().statusCode(200).body("stateVerified", is(true));

        given().queryParam("code", "auth_code_123").queryParam("state", "tampered")
                .when().get("/oauth/shopify/callback")
                .then().statusCode(400).body("error", equalTo("invalid_oauth_state"));
    }
}
