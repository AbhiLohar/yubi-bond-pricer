package com.yubi.bondpricer.engine;

import com.yubi.bondpricer.model.BondTermSheet;
import com.yubi.bondpricer.model.CashFlow;
import com.yubi.bondpricer.model.PricingResult;
import com.yubi.bondpricer.schedule.CashFlowScheduleGenerator;
import com.yubi.bondpricer.schedule.CashFlowScheduleGenerator.CashFlowSchedule;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;
import java.util.Objects;

/**
 * Arbitrary-precision bond pricing engine using {@link MathContext#DECIMAL128}
 * (34 significant digits) and {@link RoundingMode#HALF_EVEN} for audit-grade valuation
 * and analytical duration, DV01, and convexity sensitivities.
 */
public final class ExactBondPricer {

    public static final MathContext OUTPUT_MC = MathContext.DECIMAL128;
    static final MathContext WORK_MC = new MathContext(56, RoundingMode.HALF_EVEN);

    private static final BigDecimal TWO = BigDecimal.valueOf(2L);
    private static final BigDecimal HALF = new BigDecimal("0.5");
    private static final BigDecimal QUARTER = new BigDecimal("0.25");
    private static final BigDecimal ZERO_POINT_SEVEN_FIVE = new BigDecimal("0.75");
    private static final BigDecimal ONE_POINT_FIVE = new BigDecimal("1.5");
    private static final BigDecimal EPSILON = new BigDecimal("1e-56");
    private static final BigDecimal TEN_THOUSAND = BigDecimal.valueOf(10_000L);
    private static final BigDecimal LN2 = computeLn2();

    public PricingResult price(BondTermSheet bond, double ytm) {
        return price(bond, BigDecimal.valueOf(ytm));
    }

    public PricingResult price(BondTermSheet bond, BigDecimal ytm) {
        Objects.requireNonNull(bond, "bond must not be null");
        Objects.requireNonNull(ytm, "ytm must not be null");
        CashFlowSchedule schedule = CashFlowScheduleGenerator.generate(bond);
        return priceSchedule(bond.bondId(), schedule, ytm, 0);
    }

    public PricingResult priceFromCleanPrice(BondTermSheet bond, double cleanPrice) {
        return priceFromCleanPrice(bond, BigDecimal.valueOf(cleanPrice));
    }

    public PricingResult priceFromCleanPrice(BondTermSheet bond, BigDecimal cleanPrice) {
        Objects.requireNonNull(bond, "bond must not be null");
        Objects.requireNonNull(cleanPrice, "cleanPrice must not be null");
        CashFlowSchedule schedule = CashFlowScheduleGenerator.generate(bond);
        YtmSolver.ExactSolveResult solved = YtmSolver.solveExact(bond, schedule, cleanPrice);
        return priceSchedule(bond.bondId(), schedule, solved.ytm(), solved.iterations());
    }

    public BigDecimal cleanPrice(BondTermSheet bond, BigDecimal ytm) {
        return price(bond, ytm).cleanPrice();
    }

    public BigDecimal dirtyPrice(BondTermSheet bond, BigDecimal ytm) {
        return price(bond, ytm).dirtyPrice();
    }

    static PricingResult priceSchedule(
            String bondId,
            CashFlowSchedule schedule,
            BigDecimal ytm,
            int solverIterations
    ) {
        int m = schedule.compoundingPeriodsPerYear();
        BigDecimal bdM = BigDecimal.valueOf(m);
        BigDecimal periodicRate = ytm.divide(bdM, WORK_MC);
        BigDecimal base = BigDecimal.ONE.add(periodicRate, WORK_MC);
        if (base.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException(
                    "Invalid yield " + ytm + " for frequency " + m + ": 1 + y/m must be positive"
            );
        }

        BigDecimal invBase = BigDecimal.ONE.divide(base, WORK_MC);
        List<CashFlow> flows = schedule.cashFlows();

        BigDecimal dirtyPrice = BigDecimal.ZERO;
        BigDecimal weightedTime = BigDecimal.ZERO;
        BigDecimal convexitySum = BigDecimal.ZERO;

        BigDecimal currentDf = null;
        BigDecimal prevP = null;

        for (int i = 0; i < flows.size(); i++) {
            CashFlow cf = flows.get(i);
            BigDecimal p = cf.periodUnitsFromSettlement();

            if (i == 0 || cf.stub() || prevP == null
                    || p.subtract(prevP, WORK_MC).subtract(BigDecimal.ONE, WORK_MC).abs().compareTo(new BigDecimal("1e-30")) > 0) {
                currentDf = pow(base, p.negate());
            } else {
                currentDf = currentDf.multiply(invBase, WORK_MC);
            }
            prevP = p;

            BigDecimal pv = cf.totalAmount().multiply(currentDf, WORK_MC);
            dirtyPrice = dirtyPrice.add(pv, WORK_MC);

            BigDecimal tYears = p.divide(bdM, WORK_MC);
            weightedTime = weightedTime.add(tYears.multiply(pv, WORK_MC), WORK_MC);

            BigDecimal pPlusOne = p.add(BigDecimal.ONE, WORK_MC);
            convexitySum = convexitySum.add(p.multiply(pPlusOne, WORK_MC).multiply(pv, WORK_MC), WORK_MC);
        }

        BigDecimal accrued = schedule.accruedInterest();
        BigDecimal cleanPrice = dirtyPrice.subtract(accrued, WORK_MC);

        BigDecimal macaulayDuration = BigDecimal.ZERO;
        BigDecimal modifiedDuration = BigDecimal.ZERO;
        BigDecimal dv01 = BigDecimal.ZERO;
        BigDecimal convexity = BigDecimal.ZERO;

        if (dirtyPrice.compareTo(BigDecimal.ZERO) > 0) {
            macaulayDuration = weightedTime.divide(dirtyPrice, WORK_MC);
            modifiedDuration = macaulayDuration.divide(base, WORK_MC);
            dv01 = modifiedDuration.multiply(dirtyPrice, WORK_MC).divide(TEN_THOUSAND, WORK_MC);
            BigDecimal denom = dirtyPrice.multiply(bdM, WORK_MC).multiply(bdM, WORK_MC)
                    .multiply(base, WORK_MC).multiply(base, WORK_MC);
            convexity = convexitySum.divide(denom, WORK_MC);
        }

        return new PricingResult(
                bondId,
                cleanPrice.round(OUTPUT_MC),
                accrued.round(OUTPUT_MC),
                dirtyPrice.round(OUTPUT_MC),
                ytm.round(OUTPUT_MC),
                macaulayDuration.round(OUTPUT_MC),
                modifiedDuration.round(OUTPUT_MC),
                dv01.round(OUTPUT_MC),
                convexity.round(OUTPUT_MC),
                flows.size(),
                schedule.totalUndiscountedCashFlows().round(OUTPUT_MC),
                solverIterations
        );
    }

    /**
     * Evaluates dirty price and analytical first derivative dP/dy at {@code ytm} in working precision.
     */
    static BigDecimal[] dirtyPriceAndDerivative(CashFlowSchedule schedule, BigDecimal ytm) {
        int m = schedule.compoundingPeriodsPerYear();
        BigDecimal bdM = BigDecimal.valueOf(m);
        BigDecimal base = BigDecimal.ONE.add(ytm.divide(bdM, WORK_MC), WORK_MC);
        if (base.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("1 + y/m must be positive");
        }
        BigDecimal invBase = BigDecimal.ONE.divide(base, WORK_MC);
        List<CashFlow> flows = schedule.cashFlows();

        BigDecimal dirty = BigDecimal.ZERO;
        BigDecimal dDirty = BigDecimal.ZERO;
        BigDecimal currentDf = null;
        BigDecimal prevP = null;

        for (int i = 0; i < flows.size(); i++) {
            CashFlow cf = flows.get(i);
            BigDecimal p = cf.periodUnitsFromSettlement();
            if (i == 0 || cf.stub() || prevP == null
                    || p.subtract(prevP, WORK_MC).subtract(BigDecimal.ONE, WORK_MC).abs().compareTo(new BigDecimal("1e-30")) > 0) {
                currentDf = pow(base, p.negate());
            } else {
                currentDf = currentDf.multiply(invBase, WORK_MC);
            }
            prevP = p;

            BigDecimal pv = cf.totalAmount().multiply(currentDf, WORK_MC);
            dirty = dirty.add(pv, WORK_MC);
            dDirty = dDirty.subtract(p.multiply(pv, WORK_MC), WORK_MC);
        }

        dDirty = dDirty.divide(bdM.multiply(base, WORK_MC), WORK_MC);
        return new BigDecimal[]{dirty, dDirty};
    }

    /**
     * High-precision {@code base^exponent} supporting arbitrary positive bases and fractional exponents.
     */
    public static BigDecimal pow(BigDecimal base, BigDecimal exponent) {
        if (exponent.compareTo(BigDecimal.ZERO) == 0) {
            return BigDecimal.ONE;
        }
        if (base.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Base must be strictly positive for exponentiation: " + base);
        }
        if (base.compareTo(BigDecimal.ONE) == 0) {
            return BigDecimal.ONE;
        }

        BigDecimal stripped = exponent.stripTrailingZeros();
        if (stripped.scale() <= 0 && stripped.abs().compareTo(BigDecimal.valueOf(100_000L)) <= 0) {
            int n = stripped.intValueExact();
            if (n >= 0) {
                return base.pow(n, WORK_MC);
            }
            return BigDecimal.ONE.divide(base.pow(-n, WORK_MC), WORK_MC);
        }

        return exp(exponent.multiply(ln(base), WORK_MC));
    }

    /**
     * High-precision natural logarithm using power-of-2 reduction and atanh series.
     */
    public static BigDecimal ln(BigDecimal x) {
        if (x.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("ln argument must be strictly positive: " + x);
        }
        if (x.compareTo(BigDecimal.ONE) == 0) {
            return BigDecimal.ZERO;
        }

        BigDecimal u = x.round(WORK_MC);
        int k = 0;
        while (u.compareTo(ONE_POINT_FIVE) > 0) {
            u = u.multiply(HALF, WORK_MC);
            k++;
        }
        while (u.compareTo(ZERO_POINT_SEVEN_FIVE) < 0) {
            u = u.multiply(TWO, WORK_MC);
            k--;
        }

        BigDecimal lnU = atanhLn(u);
        if (k == 0) {
            return lnU;
        }
        return lnU.add(LN2.multiply(BigDecimal.valueOf(k), WORK_MC), WORK_MC);
    }

    /**
     * High-precision exponential using squaring argument reduction and Taylor series.
     */
    public static BigDecimal exp(BigDecimal x) {
        if (x.compareTo(BigDecimal.ZERO) == 0) {
            return BigDecimal.ONE;
        }

        BigDecimal r = x.round(WORK_MC);
        int squarings = 0;
        while (r.abs().compareTo(QUARTER) > 0) {
            r = r.multiply(HALF, WORK_MC);
            squarings++;
        }

        BigDecimal sum = BigDecimal.ONE;
        BigDecimal term = BigDecimal.ONE;
        int n = 1;
        while (term.abs().compareTo(EPSILON) > 0) {
            term = term.multiply(r, WORK_MC).divide(BigDecimal.valueOf(n), WORK_MC);
            sum = sum.add(term, WORK_MC);
            n++;
        }

        for (int i = 0; i < squarings; i++) {
            sum = sum.multiply(sum, WORK_MC);
        }
        return sum;
    }

    private static BigDecimal atanhLn(BigDecimal u) {
        BigDecimal z = u.subtract(BigDecimal.ONE, WORK_MC)
                .divide(u.add(BigDecimal.ONE, WORK_MC), WORK_MC);
        BigDecimal z2 = z.multiply(z, WORK_MC);
        BigDecimal term = z;
        BigDecimal sum = z;
        int denom = 1;
        while (term.abs().compareTo(EPSILON) > 0) {
            denom += 2;
            term = term.multiply(z2, WORK_MC);
            sum = sum.add(term.divide(BigDecimal.valueOf(denom), WORK_MC), WORK_MC);
        }
        return sum.multiply(TWO, WORK_MC);
    }

    private static BigDecimal computeLn2() {
        return atanhLn(TWO);
    }
}
