package com.yubi.bondpricer.schedule;

import com.yubi.bondpricer.daycount.DayCountCalculator;
import com.yubi.bondpricer.model.BondTermSheet;
import com.yubi.bondpricer.model.CashFlow;
import com.yubi.bondpricer.model.DayCountConvention;
import com.yubi.bondpricer.model.Frequency;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Generates exact cash-flow schedules supporting Annual, Semi-Annual, Quarterly,
 * and Zero-Coupon bonds, short/long front and back stub periods, EOM rules,
 * and Modified Following business-day adjustment.
 */
public final class CashFlowScheduleGenerator {

    private static final MathContext MC = DayCountCalculator.MC;

    private CashFlowScheduleGenerator() {
    }

    /**
     * Exact generated cash-flow schedule along with accrued interest at settlement.
     */
    public record CashFlowSchedule(
            List<CashFlow> cashFlows,
            BigDecimal accruedInterest,
            BigDecimal totalUndiscountedCashFlows,
            int compoundingPeriodsPerYear
    ) {
    }

    /**
     * Zero-BigDecimal primitive schedule representation used by {@code FastBatchPricer}.
     */
    public record FastSchedule(
            double[] periodUnits,
            double[] cashAmounts,
            int count,
            double accruedInterest,
            int compoundingPeriodsPerYear
    ) {
    }

    public static CashFlowSchedule generate(BondTermSheet bond) {
        return generate(bond, Set.of());
    }

    public static CashFlowSchedule generate(BondTermSheet bond, Set<LocalDate> holidays) {
        Objects.requireNonNull(bond, "bond must not be null");
        Objects.requireNonNull(holidays, "holidays must not be null");

        if (bond.frequency() == Frequency.ZERO_COUPON) {
            return generateZeroCouponExact(bond, holidays);
        }

        List<LocalDate> boundaries = buildBoundaries(bond);
        Frequency freq = bond.frequency();
        DayCountConvention dcc = bond.dayCountConvention();
        int months = freq.monthsPerPeriod();
        int f = freq.periodsPerYear();
        BigDecimal bdFreq = BigDecimal.valueOf(f);
        BigDecimal annualCoupon = bond.faceValue().multiply(bond.couponRate(), MC);
        LocalDate settlement = bond.settlementDate();

        // Locate the first period whose accrualEndDate is strictly after settlementDate
        int firstActiveIdx = -1;
        int totalPeriods = boundaries.size() - 1;
        for (int i = 0; i < totalPeriods; i++) {
            if (boundaries.get(i + 1).isAfter(settlement)) {
                firstActiveIdx = i;
                break;
            }
        }
        if (firstActiveIdx < 0) {
            throw new IllegalStateException("No cash flows remain after settlementDate " + settlement);
        }

        List<CashFlow> cashFlows = new ArrayList<>(totalPeriods - firstActiveIdx);
        BigDecimal accruedInterest = BigDecimal.ZERO;
        BigDecimal cumulativePeriods = BigDecimal.ZERO;
        BigDecimal totalUndiscounted = BigDecimal.ZERO;

        for (int i = firstActiveIdx; i < totalPeriods; i++) {
            LocalDate pStart = boundaries.get(i);
            LocalDate pEnd = boundaries.get(i + 1);
            boolean isStub = isStubPeriod(pStart, pEnd, months, bond.endOfMonthRule());
            boolean backStub = isStub && (i == totalPeriods - 1) && (i > 0 || bond.penultimateCouponDate() != null);

            BigDecimal periodFrac = DayCountCalculator.yearFraction(
                    pStart, pEnd, pStart, pEnd, freq, dcc, backStub, bond.endOfMonthRule()
            );

            BigDecimal periodDelta;
            if (i == firstActiveIdx) {
                BigDecimal accruedFrac = BigDecimal.ZERO;
                if (settlement.isAfter(pStart)) {
                    accruedFrac = DayCountCalculator.yearFraction(
                            pStart, settlement, pStart, pEnd, freq, dcc, backStub, bond.endOfMonthRule()
                    );
                    if (accruedFrac.compareTo(periodFrac) > 0) {
                        accruedFrac = periodFrac;
                    }
                    accruedInterest = annualCoupon.multiply(accruedFrac, MC);
                }
                BigDecimal remainingFrac = periodFrac.subtract(accruedFrac, MC);
                if (!isStub && periodFrac.compareTo(BigDecimal.ZERO) > 0) {
                    periodDelta = remainingFrac.divide(periodFrac, MC);
                } else {
                    periodDelta = remainingFrac.multiply(bdFreq, MC);
                }
            } else {
                if (!isStub) {
                    periodDelta = BigDecimal.ONE;
                } else {
                    periodDelta = periodFrac.multiply(bdFreq, MC);
                }
            }

            cumulativePeriods = cumulativePeriods.add(periodDelta, MC);
            BigDecimal yearFracFromSettle = cumulativePeriods.divide(bdFreq, MC);

            BigDecimal couponAmt = annualCoupon.multiply(periodFrac, MC);
            BigDecimal principalAmt = (i == totalPeriods - 1) ? bond.faceValue() : BigDecimal.ZERO;
            BigDecimal totalAmt = couponAmt.add(principalAmt, MC);
            totalUndiscounted = totalUndiscounted.add(totalAmt, MC);

            LocalDate payDate = bond.adjustPaymentDates()
                    ? adjustModifiedFollowing(pEnd, holidays)
                    : pEnd;

            cashFlows.add(new CashFlow(
                    cashFlows.size() + 1,
                    pStart,
                    pEnd,
                    payDate,
                    pStart,
                    pEnd,
                    periodFrac,
                    cumulativePeriods,
                    yearFracFromSettle,
                    couponAmt,
                    principalAmt,
                    totalAmt,
                    isStub
            ));
        }

        return new CashFlowSchedule(
                Collections.unmodifiableList(cashFlows),
                accruedInterest,
                totalUndiscounted,
                f
        );
    }

    /**
     * Generates a zero-{@code BigDecimal} primitive schedule matching {@link #generate(BondTermSheet)} exactly.
     */
    public static FastSchedule generateFast(BondTermSheet bond) {
        return generateFast(bond, Set.of());
    }

    public static FastSchedule generateFast(BondTermSheet bond, Set<LocalDate> holidays) {
        Objects.requireNonNull(bond, "bond must not be null");
        double face = bond.faceValue().doubleValue();

        if (bond.frequency() == Frequency.ZERO_COUPON) {
            double t = DayCountCalculator.yearFractionFast(
                    bond.settlementDate(), bond.maturityDate(),
                    null, null, Frequency.ZERO_COUPON, bond.dayCountConvention(), false, bond.endOfMonthRule()
            );
            return new FastSchedule(new double[]{t}, new double[]{face}, 1, 0.0, 1);
        }

        List<LocalDate> boundaries = buildBoundaries(bond);
        Frequency freq = bond.frequency();
        DayCountConvention dcc = bond.dayCountConvention();
        int months = freq.monthsPerPeriod();
        int f = freq.periodsPerYear();
        double annualCoupon = face * bond.couponRate().doubleValue();
        LocalDate settlement = bond.settlementDate();

        int totalPeriods = boundaries.size() - 1;
        int firstActiveIdx = -1;
        for (int i = 0; i < totalPeriods; i++) {
            if (boundaries.get(i + 1).isAfter(settlement)) {
                firstActiveIdx = i;
                break;
            }
        }
        if (firstActiveIdx < 0) {
            throw new IllegalStateException("No cash flows remain after settlementDate " + settlement);
        }

        int count = totalPeriods - firstActiveIdx;
        double[] periodUnits = new double[count];
        double[] cashAmounts = new double[count];
        double accruedInterest = 0.0;
        double cumulativePeriods = 0.0;

        for (int idx = 0; idx < count; idx++) {
            int i = firstActiveIdx + idx;
            LocalDate pStart = boundaries.get(i);
            LocalDate pEnd = boundaries.get(i + 1);
            boolean isStub = isStubPeriod(pStart, pEnd, months, bond.endOfMonthRule());
            boolean backStub = isStub && (i == totalPeriods - 1) && (i > 0 || bond.penultimateCouponDate() != null);

            double periodFrac = DayCountCalculator.yearFractionFast(
                    pStart, pEnd, pStart, pEnd, freq, dcc, backStub, bond.endOfMonthRule()
            );

            double periodDelta;
            if (i == firstActiveIdx) {
                double accruedFrac = 0.0;
                if (settlement.isAfter(pStart)) {
                    accruedFrac = DayCountCalculator.yearFractionFast(
                            pStart, settlement, pStart, pEnd, freq, dcc, backStub, bond.endOfMonthRule()
                    );
                    if (accruedFrac > periodFrac) {
                        accruedFrac = periodFrac;
                    }
                    accruedInterest = annualCoupon * accruedFrac;
                }
                double remainingFrac = periodFrac - accruedFrac;
                if (!isStub && periodFrac > 0.0) {
                    periodDelta = remainingFrac / periodFrac;
                } else {
                    periodDelta = remainingFrac * f;
                }
            } else {
                periodDelta = isStub ? (periodFrac * f) : 1.0;
            }

            cumulativePeriods += periodDelta;
            periodUnits[idx] = cumulativePeriods;
            double couponAmt = annualCoupon * periodFrac;
            cashAmounts[idx] = (i == totalPeriods - 1) ? (couponAmt + face) : couponAmt;
        }

        return new FastSchedule(periodUnits, cashAmounts, count, accruedInterest, f);
    }

    /**
     * Adjusts a payment date using the Modified Following business-day convention.
     */
    public static LocalDate adjustModifiedFollowing(LocalDate date, Set<LocalDate> holidays) {
        if (!isNonBusinessDay(date, holidays)) {
            return date;
        }
        LocalDate candidate = date;
        while (isNonBusinessDay(candidate, holidays)) {
            candidate = candidate.plusDays(1);
        }
        if (candidate.getMonth() != date.getMonth()) {
            candidate = date;
            while (isNonBusinessDay(candidate, holidays)) {
                candidate = candidate.minusDays(1);
            }
        }
        return candidate;
    }

    private static boolean isNonBusinessDay(LocalDate date, Set<LocalDate> holidays) {
        DayOfWeek dow = date.getDayOfWeek();
        return dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY || holidays.contains(date);
    }

    private static CashFlowSchedule generateZeroCouponExact(BondTermSheet bond, Set<LocalDate> holidays) {
        LocalDate maturity = bond.maturityDate();
        LocalDate payDate = bond.adjustPaymentDates() ? adjustModifiedFollowing(maturity, holidays) : maturity;
        BigDecimal yearFrac = DayCountCalculator.yearFraction(
                bond.settlementDate(), maturity, null, null,
                Frequency.ZERO_COUPON, bond.dayCountConvention(), false, bond.endOfMonthRule()
        );
        BigDecimal face = bond.faceValue();
        CashFlow cf = new CashFlow(
                1,
                bond.issueDate(),
                maturity,
                payDate,
                null,
                null,
                yearFrac,
                yearFrac,
                yearFrac,
                BigDecimal.ZERO,
                face,
                face,
                false
        );
        return new CashFlowSchedule(List.of(cf), BigDecimal.ZERO, face, 1);
    }

    private static List<LocalDate> buildBoundaries(BondTermSheet bond) {
        LocalDate issue = bond.issueDate();
        LocalDate maturity = bond.maturityDate();
        LocalDate firstCoupon = bond.firstCouponDate();
        LocalDate penultimate = bond.penultimateCouponDate();
        int months = bond.frequency().monthsPerPeriod();
        boolean eomRule = bond.endOfMonthRule();

        List<LocalDate> result = new ArrayList<>();

        if (firstCoupon == null && penultimate == null) {
            // Standard backward generation from maturity
            boolean preserveEom = eomRule && DayCountCalculator.isEndOfMonth(maturity);
            List<LocalDate> rev = new ArrayList<>();
            rev.add(maturity);
            int step = 1;
            while (true) {
                LocalDate prev = DayCountCalculator.stepPeriodDate(maturity, -step * months, preserveEom);
                if (!prev.isAfter(issue)) {
                    break;
                }
                rev.add(prev);
                step++;
            }
            rev.add(issue);
            Collections.reverse(rev);
            return rev;
        }

        if (firstCoupon != null && penultimate == null) {
            result.add(issue);
            result.add(firstCoupon);
            if (!firstCoupon.equals(maturity)) {
                boolean preserveEom = eomRule && DayCountCalculator.isEndOfMonth(firstCoupon);
                int step = 1;
                while (true) {
                    LocalDate next = DayCountCalculator.stepPeriodDate(firstCoupon, step * months, preserveEom);
                    if (!next.isBefore(maturity)) {
                        break;
                    }
                    result.add(next);
                    step++;
                }
                result.add(maturity);
            }
            return result;
        }

        if (firstCoupon == null) {
            // penultimate != null
            boolean preserveEom = eomRule && DayCountCalculator.isEndOfMonth(penultimate);
            List<LocalDate> rev = new ArrayList<>();
            rev.add(maturity);
            rev.add(penultimate);
            int step = 1;
            while (true) {
                LocalDate prev = DayCountCalculator.stepPeriodDate(penultimate, -step * months, preserveEom);
                if (!prev.isAfter(issue)) {
                    break;
                }
                rev.add(prev);
                step++;
            }
            rev.add(issue);
            Collections.reverse(rev);
            return rev;
        }

        // Both firstCoupon and penultimate specified
        result.add(issue);
        if (!firstCoupon.equals(penultimate)) {
            boolean preserveEom = eomRule && DayCountCalculator.isEndOfMonth(penultimate);
            List<LocalDate> midRev = new ArrayList<>();
            midRev.add(penultimate);
            int step = 1;
            while (true) {
                LocalDate prev = DayCountCalculator.stepPeriodDate(penultimate, -step * months, preserveEom);
                if (!prev.isAfter(firstCoupon)) {
                    break;
                }
                midRev.add(prev);
                step++;
            }
            result.add(firstCoupon);
            Collections.reverse(midRev);
            result.addAll(midRev);
        } else {
            result.add(firstCoupon);
        }
        result.add(maturity);
        return result;
    }

    private static boolean isStubPeriod(LocalDate pStart, LocalDate pEnd, int months, boolean endOfMonthRule) {
        boolean eomFromEnd = endOfMonthRule && DayCountCalculator.isEndOfMonth(pEnd);
        if (DayCountCalculator.stepPeriodDate(pEnd, -months, eomFromEnd).equals(pStart)) {
            return false;
        }
        boolean eomFromStart = endOfMonthRule && DayCountCalculator.isEndOfMonth(pStart);
        return !DayCountCalculator.stepPeriodDate(pStart, months, eomFromStart).equals(pEnd);
    }
}
