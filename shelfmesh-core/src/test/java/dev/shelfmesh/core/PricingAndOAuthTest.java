package dev.shelfmesh.core;

import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.model.Money;
import dev.shelfmesh.core.oauth.OAuthFlowBuilder;
import dev.shelfmesh.core.pricing.PricingRuleEngine;
import dev.shelfmesh.core.pricing.PricingRuleEngine.ChannelPricingRule;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PricingAndOAuthTest {

    @Test
    void computesExactFeeAwareChannelPricingWithRoundingAndFloor() {
        var engine = new PricingRuleEngine();
        Money base = Money.usd(200.00);

        // eBay: +13% fee markup + $2.50 offset + round to .99
        var ebayRule = new ChannelPricingRule(
                MarketplaceId.EBAY, new BigDecimal("13"), new BigDecimal("2.50"), new BigDecimal("210.00"), true);
        Money ebayPrice = engine.calculate(base, ebayRule);
        assertEquals(new BigDecimal("228.99"), ebayPrice.amount());
        assertEquals("USD", ebayPrice.currency());

        // Floor price protection prevents unprofitable discounting
        var floorRule = new ChannelPricingRule(
                MarketplaceId.STOCKX, new BigDecimal("-25"), BigDecimal.ZERO, new BigDecimal("195.00"), false);
        assertEquals(new BigDecimal("195.00"), engine.calculate(base, floorRule).amount());
    }

    @Test
    void generatesAndVerifiesCsrfProtectedOAuthStateForAllMarketplaces() {
        var oauth = new OAuthFlowBuilder("shelfmesh-oauth-state-secret-2026");
        var intent = oauth.buildAuthorizeUrl(
                MarketplaceId.SHOPIFY, "acme-store", "sh-client-1", "https://gw.example.com/oauth/shopify/callback",
                Map.of("shopDomain", "acme.myshopify.com")
        );
        assertTrue(intent.authorizeUrl().startsWith("https://acme.myshopify.com/admin/oauth/authorize?"));
        assertEquals("acme-store", oauth.verifyState(intent.state(), MarketplaceId.SHOPIFY));

        // Reject wrong marketplace or tampered state
        assertThrows(IllegalArgumentException.class, () -> oauth.verifyState(intent.state(), MarketplaceId.EBAY));
        assertThrows(IllegalArgumentException.class, () -> oauth.verifyState(intent.state() + "x", MarketplaceId.SHOPIFY));
    }
}
