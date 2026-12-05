package com.yubi.bondpricer.model;

/**
 * Coupon payment and yield compounding frequency conventions.
 */
public enum Frequency {
    ANNUAL(1, 12),
    SEMI_ANNUAL(2, 6),
    QUARTERLY(4, 3),
    ZERO_COUPON(0, 0);

    private final int periodsPerYear;
    private final int monthsPerPeriod;

    Frequency(int periodsPerYear, int monthsPerPeriod) {
        this.periodsPerYear = periodsPerYear;
        this.monthsPerPeriod = monthsPerPeriod;
    }

    /** Returns coupon payments per year (0 for zero-coupon bonds). */
    public int periodsPerYear() {
        return periodsPerYear;
    }

    /** Returns calendar months per regular coupon period (0 for zero-coupon bonds). */
    public int monthsPerPeriod() {
        return monthsPerPeriod;
    }

    /** Returns the yield compounding periods per year (1 for annual-effective zero-coupon). */
    public int compoundingPeriodsPerYear() {
        return periodsPerYear == 0 ? 1 : periodsPerYear;
    }

    public boolean isZeroCoupon() {
        return this == ZERO_COUPON;
    }
}
