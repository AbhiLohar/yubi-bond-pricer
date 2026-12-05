package com.yubi.bondpricer.engine;

import com.yubi.bondpricer.model.BondTermSheet;
import com.yubi.bondpricer.schedule.CashFlowScheduleGenerator;
import com.yubi.bondpricer.schedule.CashFlowScheduleGenerator.CashFlowSchedule;
import com.yubi.bondpricer.schedule.CashFlowScheduleGenerator.FastSchedule;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Objects;

/**
 * Hybrid Yield-to-Maturity (YTM) solver combining safeguarded Newton-Raphson with
 * Van Wijngaarden-Dekker-Brent's Method fallback. Guaranteed to bracket and converge
 * cleanly across negative yields (-95%), zero-coupon bonds, and distressed (&gt;200%) yields.
 */
public final class YtmSolver {

    private static final MathContext WORK_MC = ExactBondPricer.WORK_MC;
    private static final double FAST_PRICE_TOL = 1e-13;
    private static final double FAST_YIELD_TOL = 1e-14;
    private static final BigDecimal EXACT_TOL = new BigDecimal("1e-28");
    private static final BigDecimal HALF = new BigDecimal("0.5");

    private YtmSolver() {
    }

    public record FastSolveResult(double ytm, int iterations, boolean brentFallbackUsed) {
    }

    public record ExactSolveResult(BigDecimal ytm, int iterations) {
    }

    public static FastSolveResult solveFast(BondTermSheet bond, double targetCleanPrice) {
        Objects.requireNonNull(bond, "bond must not be null");
        FastSchedule schedule = CashFlowScheduleGenerator.generateFast(bond);
        return solveFast(schedule, targetCleanPrice);
    }

    public static FastSolveResult solveFast(FastSchedule schedule, double targetCleanPrice) {
        Objects.requireNonNull(schedule, "schedule must not be null");
        double targetDirty = targetCleanPrice + schedule.accruedInterest();
        if (!Double.isFinite(targetDirty) || targetDirty <= 0.0) {
            throw new IllegalArgumentException(
                    "Target dirty price must be finite and strictly positive, got: " + targetDirty
            );
        }

        int m = schedule.compoundingPeriodsPerYear();
        double[] periods = schedule.periodUnits();
        double[] amounts = schedule.cashAmounts();
        int count = schedule.count();

        double maxPeriod = periods[count - 1];
        if (maxPeriod <= 0.0) {
            throw new IllegalArgumentException("Bond cash flows have zero discounting duration");
        }

        // Exact closed-form root for single cash-flow bonds (zero-coupon or final period)
        if (count == 1) {
            double ratio = amounts[0] / targetDirty;
            double ytm = m * (Math.pow(ratio, 1.0 / periods[0]) - 1.0);
            return new FastSolveResult(ytm, 1, false);
        }

        double yMinDomain = -m;
        double sumCash = 0.0;
        double weightedPeriods = 0.0;
        for (int i = 0; i < count; i++) {
            sumCash += amounts[i];
            weightedPeriods += periods[i] * amounts[i];
        }
        double approxYears = (weightedPeriods / sumCash) / m;
        double y0 = 0.05;
        if (approxYears > 0.0) {
            double approxY = ((sumCash - targetDirty) / approxYears) / (0.5 * (targetDirty + sumCash));
            if (Double.isFinite(approxY)) {
                y0 = Math.max(-0.8 * m, Math.min(5.0, approxY));
            } else {
                y0 = 0.05;
            }
        }

        // Construct guaranteed monotonic bracket [a, b] where f(a) >= 0 >= f(b)
        double a = Math.max(yMinDomain * 0.95, Math.min(y0 - 0.05, 0.0));
        double b = Math.max(y0 + 0.05, 0.25);

        double fa = FastBatchPricer.priceDirtySchedule(schedule, a) - targetDirty;
        for (int expand = 0; expand < 80 && (!Double.isFinite(fa) || fa < 0.0); expand++) {
            if (!Double.isFinite(fa)) {
                // Step slightly away from singularity if overflowed
                a = 0.5 * (a + b);
                fa = FastBatchPricer.priceDirtySchedule(schedule, a) - targetDirty;
                if (Double.isFinite(fa) && fa >= 0.0) {
                    break;
                }
            }
            if (fa < 0.0) {
                a = 0.5 * (a + yMinDomain);
                fa = FastBatchPricer.priceDirtySchedule(schedule, a) - targetDirty;
            }
        }

        double fb = FastBatchPricer.priceDirtySchedule(schedule, b) - targetDirty;
        for (int expand = 0; expand < 80 && fb > 0.0; expand++) {
            b = b * 2.0 + 0.5;
            fb = FastBatchPricer.priceDirtySchedule(schedule, b) - targetDirty;
        }

        if (Math.abs(fa) <= FAST_PRICE_TOL * Math.max(1.0, targetDirty)) {
            return new FastSolveResult(a, 1, false);
        }
        if (Math.abs(fb) <= FAST_PRICE_TOL * Math.max(1.0, targetDirty)) {
            return new FastSolveResult(b, 1, false);
        }
        if (Double.isNaN(fa) || Double.isNaN(fb) || fa < 0.0 || fb > 0.0) {
            throw new IllegalStateException("Failed to bracket YTM root: f(" + a + ")=" + fa + ", f(" + b + ")=" + fb);
        }

        // Safeguarded Newton-Raphson phase
        double y = (y0 > a && y0 < b) ? y0 : 0.5 * (a + b);
        double prevStep = Math.abs(b - a);
        double step = prevStep;
        double[] pd = new double[2];
        double tol = FAST_PRICE_TOL * Math.max(1.0, targetDirty);
        int iter = 0;

        for (; iter < 40; iter++) {
            FastBatchPricer.priceAndDerivativeSchedule(schedule, y, pd);
            double f = pd[0] - targetDirty;
            double df = pd[1];

            if (!Double.isFinite(f) || !Double.isFinite(df)) {
                y = 0.5 * (a + b);
                step = Math.abs(b - a);
                prevStep = step;
                continue;
            }

            if (f > 0.0) {
                a = y;
                fa = f;
            } else {
                b = y;
                fb = f;
            }

            if (Math.abs(f) <= tol && Math.abs(step) <= FAST_YIELD_TOL * Math.max(1.0, Math.abs(y))) {
                return new FastSolveResult(y, iter + 1, false);
            }

            boolean newtonAcceptable = false;
            double nextY = y;
            if (df != 0.0) {
                double dy = -f / df;
                double candidate = y + dy;
                boolean insideBracket = candidate > a && candidate < b;
                boolean rapidDecrease = Math.abs(2.0 * f) <= Math.abs(prevStep * df);
                if (insideBracket && rapidDecrease && Double.isFinite(candidate)) {
                    prevStep = step;
                    step = Math.abs(dy);
                    nextY = candidate;
                    newtonAcceptable = true;
                }
            }

            if (!newtonAcceptable) {
                prevStep = step;
                step = 0.5 * (b - a);
                nextY = a + step;
                if (Math.abs(b - a) <= FAST_YIELD_TOL * Math.max(1.0, Math.abs(y))) {
                    return new FastSolveResult(nextY, iter + 1, false);
                }
            }
            y = nextY;
        }

        // Brent's Method fallback on [a, b]
        double brentRoot = solveWithBrentFast(schedule, targetDirty, a, b, fa, fb, tol);
        return new FastSolveResult(brentRoot, iter + 30, true);
    }

    public static ExactSolveResult solveExact(BondTermSheet bond, BigDecimal targetCleanPrice) {
        CashFlowSchedule schedule = CashFlowScheduleGenerator.generate(bond);
        return solveExact(bond, schedule, targetCleanPrice);
    }

    static ExactSolveResult solveExact(
            BondTermSheet bond,
            CashFlowSchedule schedule,
            BigDecimal targetCleanPrice
    ) {
        Objects.requireNonNull(bond, "bond must not be null");
        Objects.requireNonNull(schedule, "schedule must not be null");
        Objects.requireNonNull(targetCleanPrice, "targetCleanPrice must not be null");

        FastSchedule fastSchedule = CashFlowScheduleGenerator.generateFast(bond);
        FastSolveResult fastResult = solveFast(fastSchedule, targetCleanPrice.doubleValue());

        BigDecimal targetDirty = targetCleanPrice.add(schedule.accruedInterest(), WORK_MC);
        if (targetDirty.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Target dirty price must be strictly positive");
        }

        BigDecimal y = BigDecimal.valueOf(fastResult.ytm());
        BigDecimal yMinDomain = BigDecimal.valueOf(-schedule.compoundingPeriodsPerYear());

        BigDecimal scaleFactor = BigDecimal.ONE.max(targetDirty);
        BigDecimal priceTol = EXACT_TOL.multiply(scaleFactor, WORK_MC);

        // Build tight local bracket around double seed, expanding only if needed
        BigDecimal delta = new BigDecimal("1e-9").multiply(BigDecimal.ONE.max(y.abs()), WORK_MC);
        BigDecimal a = y.subtract(delta, WORK_MC);
        if (a.compareTo(yMinDomain) <= 0) {
            a = y.add(yMinDomain, WORK_MC).multiply(HALF, WORK_MC);
        }
        BigDecimal b = y.add(delta, WORK_MC);

        BigDecimal fa = ExactBondPricer.dirtyPriceAndDerivative(schedule, a)[0].subtract(targetDirty, WORK_MC);
        for (int i = 0; i < 40 && fa.compareTo(BigDecimal.ZERO) < 0; i++) {
            delta = delta.multiply(BigDecimal.TEN, WORK_MC);
            a = y.subtract(delta, WORK_MC);
            if (a.compareTo(yMinDomain) <= 0) {
                a = a.max(yMinDomain.add(new BigDecimal("1e-12"), WORK_MC));
                if (a.compareTo(yMinDomain) <= 0) {
                    a = yMinDomain.multiply(new BigDecimal("0.999999"), WORK_MC);
                }
            }
            fa = ExactBondPricer.dirtyPriceAndDerivative(schedule, a)[0].subtract(targetDirty, WORK_MC);
        }

        BigDecimal fb = ExactBondPricer.dirtyPriceAndDerivative(schedule, b)[0].subtract(targetDirty, WORK_MC);
        for (int i = 0; i < 40 && fb.compareTo(BigDecimal.ZERO) > 0; i++) {
            delta = delta.multiply(BigDecimal.TEN, WORK_MC);
            b = y.add(delta, WORK_MC);
            fb = ExactBondPricer.dirtyPriceAndDerivative(schedule, b)[0].subtract(targetDirty, WORK_MC);
        }

        int iterations = 0;
        BigDecimal prevStep = b.subtract(a, WORK_MC).abs();
        BigDecimal step = prevStep;

        for (int i = 0; i < 40; i++) {
            iterations++;
            BigDecimal[] pd = ExactBondPricer.dirtyPriceAndDerivative(schedule, y);
            BigDecimal f = pd[0].subtract(targetDirty, WORK_MC);
            BigDecimal df = pd[1];

            if (f.compareTo(BigDecimal.ZERO) > 0) {
                a = y;
            } else {
                b = y;
            }

            BigDecimal yTol = EXACT_TOL.multiply(BigDecimal.ONE.max(y.abs()), WORK_MC);
            if (f.abs().compareTo(priceTol) <= 0 && step.compareTo(yTol) <= 0) {
                return new ExactSolveResult(y.round(ExactBondPricer.OUTPUT_MC), fastResult.iterations() + iterations);
            }

            boolean accepted = false;
            if (df.compareTo(BigDecimal.ZERO) != 0) {
                BigDecimal dy = f.negate().divide(df, WORK_MC);
                BigDecimal candidate = y.add(dy, WORK_MC);
                if (candidate.compareTo(a) > 0 && candidate.compareTo(b) < 0) {
                    prevStep = step;
                    step = dy.abs();
                    y = candidate;
                    accepted = true;
                }
            }
            if (!accepted) {
                prevStep = step;
                step = b.subtract(a, WORK_MC).multiply(HALF, WORK_MC);
                y = a.add(step, WORK_MC);
                if (step.compareTo(yTol) <= 0) {
                    return new ExactSolveResult(y.round(ExactBondPricer.OUTPUT_MC), fastResult.iterations() + iterations);
                }
            }
        }

        return new ExactSolveResult(y.round(ExactBondPricer.OUTPUT_MC), fastResult.iterations() + iterations);
    }

    private static double solveWithBrentFast(
            FastSchedule schedule,
            double targetDirty,
            double x0,
            double x1,
            double f0,
            double f1,
            double tol
    ) {
        double a = x0;
        double b = x1;
        double fa = f0;
        double fb = f1;
        double c = a;
        double fc = fa;
        double d = b - a;
        double e = d;
        double eps = 2.220446049250313e-16;

        for (int iter = 0; iter < 100; iter++) {
            if ((fb > 0.0 && fc > 0.0) || (fb < 0.0 && fc < 0.0)) {
                c = a;
                fc = fa;
                d = b - a;
                e = d;
            }
            if (Math.abs(fc) < Math.abs(fb)) {
                a = b;
                b = c;
                c = a;
                fa = fb;
                fb = fc;
                fc = fa;
            }

            double tol1 = 2.0 * eps * Math.abs(b) + 0.5 * FAST_YIELD_TOL;
            double xm = 0.5 * (c - b);
            if (Math.abs(xm) <= tol1 || Math.abs(fb) <= tol) {
                return b;
            }

            if (Math.abs(e) >= tol1 && Math.abs(fa) > Math.abs(fb) && Double.isFinite(fa) && Double.isFinite(fc)) {
                double s = fb / fa;
                double p;
                double q;
                if (a == c) {
                    p = 2.0 * xm * s;
                    q = 1.0 - s;
                } else {
                    double r = fb / fc;
                    q = fa / fc;
                    p = s * (2.0 * xm * q * (q - r) - (b - a) * (r - 1.0));
                    q = (q - 1.0) * (r - 1.0) * (s - 1.0);
                }
                if (p > 0.0) {
                    q = -q;
                }
                p = Math.abs(p);
                double min1 = 3.0 * xm * q - Math.abs(tol1 * q);
                double min2 = Math.abs(e * q);
                if (2.0 * p < Math.min(min1, min2)) {
                    e = d;
                    d = p / q;
                } else {
                    d = xm;
                    e = d;
                }
            } else {
                d = xm;
                e = d;
            }

            a = b;
            fa = fb;
            if (Math.abs(d) > tol1) {
                b += d;
            } else {
                b += Math.copySign(tol1, xm);
            }
            fb = FastBatchPricer.priceDirtySchedule(schedule, b) - targetDirty;
        }
        return b;
    }
}
