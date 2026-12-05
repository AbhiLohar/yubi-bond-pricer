package com.yubi.bondpricer.daycount;

import com.yubi.bondpricer.model.DayCountConvention;
import com.yubi.bondpricer.model.Frequency;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.Year;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Exact and primitive-double day-count fraction calculator supporting
 * ACT/ACT ICMA (Rule 251), ACT/365 Fixed, ACT/360, and 30/360 US (SIA/ISDA EOM).
 */
public final class DayCountCalculator {

    public static final MathContext MC = new MathContext(34, RoundingMode.HALF_EVEN);
    private static final BigDecimal BD_360 = BigDecimal.valueOf(360L);
    private static final BigDecimal BD_365 = BigDecimal.valueOf(365L);

    private DayCountCalculator() {
    }

    /**
     * Computes exact {@link BigDecimal} year fraction with default ICMA annual/ISDA reference period.
     */
    public static BigDecimal yearFraction(
            LocalDate start,
            LocalDate end,
            DayCountConvention convention
    ) {
        return yearFraction(start, end, null, null, Frequency.ZERO_COUPON, convention, false, true);
    }

    /**
     * Computes exact {@link BigDecimal} year fraction using explicit reference period and frequency.
     */
    public static BigDecimal yearFraction(
            LocalDate start,
            LocalDate end,
            LocalDate refStart,
            LocalDate refEnd,
            Frequency frequency,
            DayCountConvention convention
    ) {
        return yearFraction(start, end, refStart, refEnd, frequency, convention, false, true);
    }

    /**
     * Computes exact {@link BigDecimal} year fraction with full stub and EOM metadata.
     */
    public static BigDecimal yearFraction(
            LocalDate start,
            LocalDate end,
            LocalDate refStart,
            LocalDate refEnd,
            Frequency frequency,
            DayCountConvention convention,
            boolean forwardFromRefStart,
            boolean endOfMonthRule
    ) {
        validateRange(start, end, convention);
        Objects.requireNonNull(frequency, "frequency must not be null");

        if (start.equals(end)) {
            return BigDecimal.ZERO;
        }

        return switch (convention) {
            case ACT_365_FIXED -> BigDecimal.valueOf(ChronoUnit.DAYS.between(start, end)).divide(BD_365, MC);
            case ACT_360 -> BigDecimal.valueOf(ChronoUnit.DAYS.between(start, end)).divide(BD_360, MC);
            case THIRTY_360_US -> BigDecimal.valueOf(thirty360UsDays(start, end)).divide(BD_360, MC);
            case ACT_ACT_ICMA -> icmaExact(start, end, refStart, refEnd, frequency, forwardFromRefStart, endOfMonthRule);
        };
    }

    /**
     * Zero-allocation {@code double} primitive year fraction for high-throughput batch pricing.
     */
    public static double yearFractionFast(
            LocalDate start,
            LocalDate end,
            LocalDate refStart,
            LocalDate refEnd,
            Frequency frequency,
            DayCountConvention convention,
            boolean forwardFromRefStart,
            boolean endOfMonthRule
    ) {
        validateRange(start, end, convention);
        Objects.requireNonNull(frequency, "frequency must not be null");

        if (start.equals(end)) {
            return 0.0;
        }

        return switch (convention) {
            case ACT_365_FIXED -> ChronoUnit.DAYS.between(start, end) / 365.0;
            case ACT_360 -> ChronoUnit.DAYS.between(start, end) / 360.0;
            case THIRTY_360_US -> thirty360UsDays(start, end) / 360.0;
            case ACT_ACT_ICMA -> icmaFast(start, end, refStart, refEnd, frequency, forwardFromRefStart, endOfMonthRule);
        };
    }

    /**
     * Computes 30/360 US (SIA / ISDA Bond Basis) day count between {@code start} and {@code end}.
     */
    public static long thirty360UsDays(LocalDate start, LocalDate end) {
        validateRange(start, end, DayCountConvention.THIRTY_360_US);
        int y1 = start.getYear();
        int m1 = start.getMonthValue();
        int d1 = start.getDayOfMonth();

        int y2 = end.getYear();
        int m2 = end.getMonthValue();
        int d2 = end.getDayOfMonth();

        boolean isEndOfFeb1 = (m1 == 2 && d1 == start.lengthOfMonth());
        boolean isEndOfFeb2 = (m2 == 2 && d2 == end.lengthOfMonth());

        if (isEndOfFeb1 && isEndOfFeb2) {
            d2 = 30;
        }
        if (isEndOfFeb1) {
            d1 = 30;
        }
        if (d2 == 31 && (d1 == 30 || d1 == 31)) {
            d2 = 30;
        }
        if (d1 == 31) {
            d1 = 30;
        }

        return 360L * (y2 - y1) + 30L * (m2 - m1) + (d2 - d1);
    }

    /**
     * Steps backward or forward by {@code months} while preserving end-of-month alignment when enabled.
     */
    public static LocalDate stepPeriodDate(LocalDate anchor, int monthsDelta, boolean preserveEom) {
        LocalDate shifted = anchor.plusMonths(monthsDelta);
        if (preserveEom && isEndOfMonth(anchor)) {
            return shifted.withDayOfMonth(shifted.lengthOfMonth());
        }
        return shifted;
    }

    public static boolean isEndOfMonth(LocalDate date) {
        return date.getDayOfMonth() == date.lengthOfMonth();
    }

    private static BigDecimal icmaExact(
            LocalDate start,
            LocalDate end,
            LocalDate refStart,
            LocalDate refEnd,
            Frequency frequency,
            boolean forwardFromRefStart,
            boolean endOfMonthRule
    ) {
        if (frequency == Frequency.ZERO_COUPON || refStart == null || refEnd == null) {
            return isdaActActExact(start, end);
        }

        int months = frequency.monthsPerPeriod();
        int periodsPerYear = frequency.periodsPerYear();

        if (!forwardFromRefStart) {
            boolean preserveEom = endOfMonthRule && isEndOfMonth(refEnd);
            LocalDate nominalPrev = stepPeriodDate(refEnd, -months, preserveEom);
            if (!refStart.isBefore(nominalPrev) && !start.isBefore(nominalPrev) && !end.isAfter(refEnd)) {
                long numDays = ChronoUnit.DAYS.between(start, end);
                long denDays = periodsPerYear * ChronoUnit.DAYS.between(nominalPrev, refEnd);
                return BigDecimal.valueOf(numDays).divide(BigDecimal.valueOf(denDays), MC);
            }
            BigDecimal sum = BigDecimal.ZERO;
            int step = 0;
            LocalDate cursorEnd = refEnd;
            while (cursorEnd.isAfter(start)) {
                step++;
                LocalDate cursorStart = stepPeriodDate(refEnd, -step * months, preserveEom);
                LocalDate overlapStart = start.isAfter(cursorStart) ? start : cursorStart;
                LocalDate overlapEnd = end.isBefore(cursorEnd) ? end : cursorEnd;
                if (overlapEnd.isAfter(overlapStart)) {
                    long num = ChronoUnit.DAYS.between(overlapStart, overlapEnd);
                    long den = periodsPerYear * ChronoUnit.DAYS.between(cursorStart, cursorEnd);
                    sum = sum.add(BigDecimal.valueOf(num).divide(BigDecimal.valueOf(den), MC), MC);
                }
                cursorEnd = cursorStart;
            }
            return sum;
        } else {
            boolean preserveEom = endOfMonthRule && isEndOfMonth(refStart);
            LocalDate nominalNext = stepPeriodDate(refStart, months, preserveEom);
            if (!refEnd.isAfter(nominalNext) && !start.isBefore(refStart) && !end.isAfter(nominalNext)) {
                long numDays = ChronoUnit.DAYS.between(start, end);
                long denDays = periodsPerYear * ChronoUnit.DAYS.between(refStart, nominalNext);
                return BigDecimal.valueOf(numDays).divide(BigDecimal.valueOf(denDays), MC);
            }
            BigDecimal sum = BigDecimal.ZERO;
            int step = 0;
            LocalDate cursorStart = refStart;
            while (cursorStart.isBefore(end)) {
                step++;
                LocalDate cursorEnd = stepPeriodDate(refStart, step * months, preserveEom);
                LocalDate overlapStart = start.isAfter(cursorStart) ? start : cursorStart;
                LocalDate overlapEnd = end.isBefore(cursorEnd) ? end : cursorEnd;
                if (overlapEnd.isAfter(overlapStart)) {
                    long num = ChronoUnit.DAYS.between(overlapStart, overlapEnd);
                    long den = periodsPerYear * ChronoUnit.DAYS.between(cursorStart, cursorEnd);
                    sum = sum.add(BigDecimal.valueOf(num).divide(BigDecimal.valueOf(den), MC), MC);
                }
                cursorStart = cursorEnd;
            }
            return sum;
        }
    }

    private static double icmaFast(
            LocalDate start,
            LocalDate end,
            LocalDate refStart,
            LocalDate refEnd,
            Frequency frequency,
            boolean forwardFromRefStart,
            boolean endOfMonthRule
    ) {
        if (frequency == Frequency.ZERO_COUPON || refStart == null || refEnd == null) {
            return isdaActActFast(start, end);
        }

        int months = frequency.monthsPerPeriod();
        int periodsPerYear = frequency.periodsPerYear();

        if (!forwardFromRefStart) {
            boolean preserveEom = endOfMonthRule && isEndOfMonth(refEnd);
            LocalDate nominalPrev = stepPeriodDate(refEnd, -months, preserveEom);
            if (!refStart.isBefore(nominalPrev) && !start.isBefore(nominalPrev) && !end.isAfter(refEnd)) {
                double numDays = ChronoUnit.DAYS.between(start, end);
                double denDays = periodsPerYear * (double) ChronoUnit.DAYS.between(nominalPrev, refEnd);
                return numDays / denDays;
            }
            double sum = 0.0;
            int step = 0;
            LocalDate cursorEnd = refEnd;
            while (cursorEnd.isAfter(start)) {
                step++;
                LocalDate cursorStart = stepPeriodDate(refEnd, -step * months, preserveEom);
                LocalDate overlapStart = start.isAfter(cursorStart) ? start : cursorStart;
                LocalDate overlapEnd = end.isBefore(cursorEnd) ? end : cursorEnd;
                if (overlapEnd.isAfter(overlapStart)) {
                    double num = ChronoUnit.DAYS.between(overlapStart, overlapEnd);
                    double den = periodsPerYear * (double) ChronoUnit.DAYS.between(cursorStart, cursorEnd);
                    sum += num / den;
                }
                cursorEnd = cursorStart;
            }
            return sum;
        } else {
            boolean preserveEom = endOfMonthRule && isEndOfMonth(refStart);
            LocalDate nominalNext = stepPeriodDate(refStart, months, preserveEom);
            if (!refEnd.isAfter(nominalNext) && !start.isBefore(refStart) && !end.isAfter(nominalNext)) {
                double numDays = ChronoUnit.DAYS.between(start, end);
                double denDays = periodsPerYear * (double) ChronoUnit.DAYS.between(refStart, nominalNext);
                return numDays / denDays;
            }
            double sum = 0.0;
            int step = 0;
            LocalDate cursorStart = refStart;
            while (cursorStart.isBefore(end)) {
                step++;
                LocalDate cursorEnd = stepPeriodDate(refStart, step * months, preserveEom);
                LocalDate overlapStart = start.isAfter(cursorStart) ? start : cursorStart;
                LocalDate overlapEnd = end.isBefore(cursorEnd) ? end : cursorEnd;
                if (overlapEnd.isAfter(overlapStart)) {
                    double num = ChronoUnit.DAYS.between(overlapStart, overlapEnd);
                    double den = periodsPerYear * (double) ChronoUnit.DAYS.between(cursorStart, cursorEnd);
                    sum += num / den;
                }
                cursorStart = cursorEnd;
            }
            return sum;
        }
    }

    private static BigDecimal isdaActActExact(LocalDate start, LocalDate end) {
        int startYear = start.getYear();
        int endYear = end.getYear();
        if (startYear == endYear) {
            long days = ChronoUnit.DAYS.between(start, end);
            long yearLen = Year.isLeap(startYear) ? 366L : 365L;
            return BigDecimal.valueOf(days).divide(BigDecimal.valueOf(yearLen), MC);
        }
        BigDecimal total = BigDecimal.ZERO;
        LocalDate jan1Next = LocalDate.of(startYear + 1, 1, 1);
        long firstDays = ChronoUnit.DAYS.between(start, jan1Next);
        total = total.add(
                BigDecimal.valueOf(firstDays).divide(BigDecimal.valueOf(Year.isLeap(startYear) ? 366L : 365L), MC),
                MC
        );
        for (int y = startYear + 1; y < endYear; y++) {
            total = total.add(BigDecimal.ONE, MC);
        }
        LocalDate jan1End = LocalDate.of(endYear, 1, 1);
        long lastDays = ChronoUnit.DAYS.between(jan1End, end);
        if (lastDays > 0) {
            total = total.add(
                    BigDecimal.valueOf(lastDays).divide(BigDecimal.valueOf(Year.isLeap(endYear) ? 366L : 365L), MC),
                    MC
            );
        }
        return total;
    }

    private static double isdaActActFast(LocalDate start, LocalDate end) {
        int startYear = start.getYear();
        int endYear = end.getYear();
        if (startYear == endYear) {
            double days = ChronoUnit.DAYS.between(start, end);
            double yearLen = Year.isLeap(startYear) ? 366.0 : 365.0;
            return days / yearLen;
        }
        double total = 0.0;
        LocalDate jan1Next = LocalDate.of(startYear + 1, 1, 1);
        total += ChronoUnit.DAYS.between(start, jan1Next) / (Year.isLeap(startYear) ? 366.0 : 365.0);
        total += (endYear - startYear - 1);
        LocalDate jan1End = LocalDate.of(endYear, 1, 1);
        long lastDays = ChronoUnit.DAYS.between(jan1End, end);
        if (lastDays > 0) {
            total += lastDays / (Year.isLeap(endYear) ? 366.0 : 365.0);
        }
        return total;
    }

    private static void validateRange(LocalDate start, LocalDate end, DayCountConvention convention) {
        Objects.requireNonNull(start, "start date must not be null");
        Objects.requireNonNull(end, "end date must not be null");
        Objects.requireNonNull(convention, "dayCountConvention must not be null");
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("start date " + start + " must not be after end date " + end);
        }
    }
}
