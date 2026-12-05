package com.yubi.bondpricer;

import com.yubi.bondpricer.daycount.DayCountCalculator;
import com.yubi.bondpricer.model.DayCountConvention;
import com.yubi.bondpricer.model.Frequency;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DayCountTest {

    @Test
    void act365FixedAcrossLeapAndNonLeapYears() {
        LocalDate leapStart = LocalDate.of(2024, 1, 1);
        LocalDate leapEnd = LocalDate.of(2025, 1, 1);
        BigDecimal yfLeap = DayCountCalculator.yearFraction(leapStart, leapEnd, DayCountConvention.ACT_365_FIXED);
        assertEquals(366.0 / 365.0, yfLeap.doubleValue(), 1e-15);

        LocalDate nonLeapStart = LocalDate.of(2023, 1, 1);
        LocalDate nonLeapEnd = LocalDate.of(2024, 1, 1);
        BigDecimal yfNonLeap = DayCountCalculator.yearFraction(nonLeapStart, nonLeapEnd, DayCountConvention.ACT_365_FIXED);
        assertEquals(1.0, yfNonLeap.doubleValue(), 1e-15);
    }

    @Test
    void act360CountsActualDaysOver360() {
        LocalDate start = LocalDate.of(2024, 2, 1);
        LocalDate end = LocalDate.of(2024, 3, 1); // 29 days in 2024 leap year
        BigDecimal yf = DayCountCalculator.yearFraction(start, end, DayCountConvention.ACT_360);
        assertEquals(29.0 / 360.0, yf.doubleValue(), 1e-15);
    }

    @Test
    void thirty360UsEndOfMonthAndFeb29Rules() {
        // Leap Feb 29 to non-leap Feb 28: both EOM -> 360 days = 1.0 year
        assertEquals(360L, DayCountCalculator.thirty360UsDays(
                LocalDate.of(2024, 2, 29), LocalDate.of(2025, 2, 28)));
        // Non-leap Feb 28 to leap Feb 29: both EOM -> 360 days = 1.0 year
        assertEquals(360L, DayCountCalculator.thirty360UsDays(
                LocalDate.of(2023, 2, 28), LocalDate.of(2024, 2, 29)));
        // Feb 29 (EOM) -> Mar 31: D1=30, D2=30 -> 30 days
        assertEquals(30L, DayCountCalculator.thirty360UsDays(
                LocalDate.of(2024, 2, 29), LocalDate.of(2024, 3, 31)));
        // Feb 28 in leap year (NOT EOM!) -> Mar 31: D1=28, D2=31 -> 33 days
        assertEquals(33L, DayCountCalculator.thirty360UsDays(
                LocalDate.of(2024, 2, 28), LocalDate.of(2024, 3, 31)));
        // Jan 31 -> Mar 31: D1=30, D2=30 -> 60 days
        assertEquals(60L, DayCountCalculator.thirty360UsDays(
                LocalDate.of(2024, 1, 31), LocalDate.of(2024, 3, 31)));
        // Jan 30 -> Mar 31: D1=30, D2=30 -> 60 days
        assertEquals(60L, DayCountCalculator.thirty360UsDays(
                LocalDate.of(2024, 1, 30), LocalDate.of(2024, 3, 31)));
        // Jan 29 -> Mar 31: D1=29, D2=31 -> 62 days
        assertEquals(62L, DayCountCalculator.thirty360UsDays(
                LocalDate.of(2024, 1, 29), LocalDate.of(2024, 3, 31)));

        BigDecimal yf = DayCountCalculator.yearFraction(
                LocalDate.of(2024, 2, 29), LocalDate.of(2025, 2, 28), DayCountConvention.THIRTY_360_US);
        assertEquals(0, BigDecimal.ONE.compareTo(yf));
    }

    @Test
    void actActIcmaHandlesLeapYearsRegularPeriodsAndStubs() {
        // ISDA calendar split across leap boundaries
        BigDecimal fullLeapYear = DayCountCalculator.yearFraction(
                LocalDate.of(2024, 1, 1), LocalDate.of(2025, 1, 1), DayCountConvention.ACT_ACT_ICMA);
        assertEquals(0, BigDecimal.ONE.compareTo(fullLeapYear));

        BigDecimal feb28ToMar1Leap = DayCountCalculator.yearFraction(
                LocalDate.of(2024, 2, 28), LocalDate.of(2024, 3, 1), DayCountConvention.ACT_ACT_ICMA);
        assertEquals(2.0 / 366.0, feb28ToMar1Leap.doubleValue(), 1e-15);

        // Non-leap century year 2100 has 365 days
        BigDecimal feb28ToMar1_2100 = DayCountCalculator.yearFraction(
                LocalDate.of(2100, 2, 28), LocalDate.of(2100, 3, 1), DayCountConvention.ACT_ACT_ICMA);
        assertEquals(1.0 / 365.0, feb28ToMar1_2100.doubleValue(), 1e-15);

        // Regular semi-annual period including Feb 29 is exactly 0.5
        LocalDate pStart = LocalDate.of(2023, 8, 31);
        LocalDate pEnd = LocalDate.of(2024, 2, 29);
        BigDecimal regSemi = DayCountCalculator.yearFraction(
                pStart, pEnd, pStart, pEnd, Frequency.SEMI_ANNUAL, DayCountConvention.ACT_ACT_ICMA, false, true);
        assertEquals(0, new BigDecimal("0.5").compareTo(regSemi));

        // Long front stub (9 months) under ICMA Rule 251 splits into notional 6m + 3m
        LocalDate stubStart = LocalDate.of(2024, 1, 15);
        LocalDate stubEnd = LocalDate.of(2024, 10, 15);
        BigDecimal longStub = DayCountCalculator.yearFraction(
                stubStart, stubEnd, stubStart, stubEnd, Frequency.SEMI_ANNUAL, DayCountConvention.ACT_ACT_ICMA, false, true);
        // [2023-10-15, 2024-04-15] has 183 days, overlap [Jan 15, Apr 15] = 91 days; [Apr 15, Oct 15] = 0.5
        double expected = 0.5 + (91.0 / (2.0 * 183.0));
        assertEquals(expected, longStub.doubleValue(), 1e-14);
    }

    @Test
    void exactAndFastDayCountsAgreeAndRejectInvalidDates() {
        LocalDate start = LocalDate.of(2024, 2, 29);
        LocalDate end = LocalDate.of(2027, 8, 31);
        for (DayCountConvention dcc : DayCountConvention.values()) {
            BigDecimal exact = DayCountCalculator.yearFraction(start, end, dcc);
            double fast = DayCountCalculator.yearFractionFast(
                    start, end, null, null, Frequency.ZERO_COUPON, dcc, false, true);
            assertTrue(Math.abs(exact.doubleValue() - fast) < 1e-14, "Mismatch for " + dcc);
        }

        assertEquals(0, BigDecimal.ZERO.compareTo(
                DayCountCalculator.yearFraction(start, start, DayCountConvention.ACT_365_FIXED)));

        assertThrows(IllegalArgumentException.class, () ->
                DayCountCalculator.yearFraction(end, start, DayCountConvention.ACT_ACT_ICMA));
    }
}
