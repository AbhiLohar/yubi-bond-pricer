package com.yubi.bondpricer.model;

import java.math.BigDecimal;

/**
 * Complete bond valuation and first/second-order risk sensitivity result.
 */
public record PricingResult(
        String bondId,
        BigDecimal cleanPrice,
        BigDecimal accruedInterest,
        BigDecimal dirtyPrice,
        BigDecimal ytm,
        BigDecimal macaulayDuration,
        BigDecimal modifiedDuration,
        BigDecimal dv01,
        BigDecimal convexity,
        int remainingCashFlows,
        BigDecimal totalUndiscountedCashFlows,
        int solverIterations
) {
}
