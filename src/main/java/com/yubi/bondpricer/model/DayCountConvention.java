package com.yubi.bondpricer.model;

/**
 * Supported fixed-income day-count conventions for accrual and discounting calculations.
 */
public enum DayCountConvention {
    /** Actual/Actual ICMA (Rule 251) with leap-year and notional stub period handling. */
    ACT_ACT_ICMA,
    /** Actual/365 Fixed day-count convention. */
    ACT_365_FIXED,
    /** Actual/360 money-market day-count convention. */
    ACT_360,
    /** 30/360 US (SIA / ISDA Bond Basis) with February end-of-month rules. */
    THIRTY_360_US
}
