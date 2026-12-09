package dev.shelfmesh.core.pricing;

import dev.shelfmesh.core.model.MarketplaceId;
import dev.shelfmesh.core.model.Money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Exact {@link BigDecimal} fee-aware channel pricing engine (zero floating-point drift).
 * Computes profitable per-marketplace listing prices from a single base price using percentage markup,
 * fixed fee offset, psychological rounding (e.g. .99), and a strict minimum margin floor.
 */
public final class PricingRuleEngine {

    public record ChannelPricingRule(
            MarketplaceId marketplace,
            BigDecimal markupPercent,
            BigDecimal fixedOffset,
            BigDecimal minFloorPrice,
            boolean roundTo99Cents
    ) {
        public ChannelPricingRule {
            Objects.requireNonNull(marketplace, "marketplace must not be null");
            markupPercent = markupPercent == null ? BigDecimal.ZERO : markupPercent;
            fixedOffset = fixedOffset == null ? BigDecimal.ZERO : fixedOffset;
        }

        public static ChannelPricingRule passthrough(MarketplaceId id) {
            return new ChannelPricingRule(id, BigDecimal.ZERO, BigDecimal.ZERO, null, false);
        }
    }

    public Money calculate(Money basePrice, ChannelPricingRule rule) {
        Objects.requireNonNull(basePrice, "basePrice must not be null");
        if (rule == null) return basePrice;

        BigDecimal multiplier = BigDecimal.ONE.add(
                rule.markupPercent().divide(BigDecimal.valueOf(100), 6, RoundingMode.HALF_UP)
        );
        BigDecimal computed = basePrice.amount()
                .multiply(multiplier)
                .add(rule.fixedOffset())
                .setScale(2, RoundingMode.HALF_UP);

        if (rule.roundTo99Cents() && computed.compareTo(BigDecimal.ONE) >= 0) {
            BigDecimal whole = computed.setScale(0, RoundingMode.FLOOR);
            computed = whole.add(new BigDecimal("0.99"));
        }

        if (rule.minFloorPrice() != null && computed.compareTo(rule.minFloorPrice()) < 0) {
            computed = rule.minFloorPrice().setScale(2, RoundingMode.HALF_UP);
        }

        return new Money(computed, basePrice.currency());
    }
}
