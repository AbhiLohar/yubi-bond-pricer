package com.yubi.bondpricer.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Immutable scheduled cash flow containing exact accrual metadata, discounting exponents,
 * and coupon/principal cash amounts.
 */
public record CashFlow(
        int periodIndex,
        LocalDate accrualStartDate,
        LocalDate accrualEndDate,
        LocalDate paymentDate,
        LocalDate refPeriodStart,
        LocalDate refPeriodEnd,
        BigDecimal accrualFraction,
        BigDecimal periodUnitsFromSettlement,
        BigDecimal yearFractionFromSettlement,
        BigDecimal couponAmount,
        BigDecimal principalAmount,
        BigDecimal totalAmount,
        boolean stub
) {
}
