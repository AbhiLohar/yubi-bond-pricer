package com.yubi.bondpricer.model;

import java.math.BigDecimal;
import java.util.List;

/**
 * Primary issuance demand elasticity and optimal clearing price/yield output.
 */
public record ElasticityResult(
        String bondId,
        String demandModel,
        BigDecimal evaluatedPrice,
        BigDecimal evaluatedYield,
        BigDecimal benchmarkYield,
        BigDecimal yieldSpreadBps,
        BigDecimal demandQuantity,
        BigDecimal pointElasticity,
        BigDecimal revenue,
        BigDecimal revenuePriceSensitivity,
        BigDecimal revenueYieldSensitivity,
        BigDecimal optimalClearingPrice,
        BigDecimal optimalClearingYield,
        BigDecimal optimalYieldSpreadBps,
        BigDecimal optimalDemandQuantity,
        BigDecimal optimalRevenue,
        BigDecimal fullSubscriptionPrice,
        BigDecimal fullSubscriptionYield,
        List<DemandCurvePoint> curvePoints
) {
    /** Single point sampled along the primary-issuance demand curve. */
    public record DemandCurvePoint(
            BigDecimal spreadBps,
            BigDecimal yield,
            BigDecimal price,
            BigDecimal demandQuantity,
            BigDecimal pointElasticity,
            BigDecimal revenue
    ) {
    }
}
