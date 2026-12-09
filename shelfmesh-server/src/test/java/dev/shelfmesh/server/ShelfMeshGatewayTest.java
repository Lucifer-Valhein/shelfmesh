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
    void listsAllNineRegisteredMarketplaceAdapters() {
        given()
                .when().get("/api/v1/marketplaces")
                .then()
                .statusCode(200)
                .body("size()", equalTo(9))
                .body("slug", hasItems(
                        "mock", "shopify", "ebay", "goat", "stockx",
                        "poizon", "woocommerce", "etsy", "tiktok-shop"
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

        // 7. Health, Outbox & OpenAPI probes are up
        given().when().get("/q/health/ready").then().statusCode(200).body("status", equalTo("UP"));
        given().when().get("/api/v1/outbox").then().statusCode(200);
        given().when().post("/api/v1/outbox/process").then().statusCode(200).body("claimed", equalTo(0));
        given().when().get("/q/openapi").then().statusCode(200);
    }
}
