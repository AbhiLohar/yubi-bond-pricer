package com.yubi.bondpricer.engine;

import com.yubi.bondpricer.model.BondTermSheet;
import com.yubi.bondpricer.schedule.CashFlowScheduleGenerator;
import com.yubi.bondpricer.schedule.CashFlowScheduleGenerator.FastSchedule;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveAction;

/**
 * High-throughput primitive-{@code double} and {@link ForkJoinPool} parallel pricing engine
 * built to price 100,000+ heterogeneous bonds with sub-millisecond tail latency while maintaining
 * numerical parity (&lt; 1e-6) against {@link ExactBondPricer}.
 */
public final class FastBatchPricer {

    private static final int SEQUENTIAL_THRESHOLD = 256;
    private static final ForkJoinPool SHARED_POOL = new ForkJoinPool(
            Math.max(2, Runtime.getRuntime().availableProcessors())
    );

    public record FastValuation(
            double cleanPrice,
            double accruedInterest,
            double dirtyPrice,
            double macaulayDuration,
            double modifiedDuration,
            double dv01,
            double convexity
    ) {
    }

    public record BatchPricingOutput(
            double[] cleanPrices,
            long[] perBondLatenciesNs,
            long totalElapsedNs
    ) {
    }

    private final ForkJoinPool pool;

    public FastBatchPricer() {
        this(SHARED_POOL);
    }

    public FastBatchPricer(ForkJoinPool pool) {
        this.pool = Objects.requireNonNull(pool, "pool must not be null");
    }

    public double priceClean(BondTermSheet bond, double ytm) {
        FastSchedule schedule = CashFlowScheduleGenerator.generateFast(bond);
        return priceCleanSchedule(schedule, ytm);
    }

    public double priceDirty(BondTermSheet bond, double ytm) {
        FastSchedule schedule = CashFlowScheduleGenerator.generateFast(bond);
        return priceDirtySchedule(schedule, ytm);
    }

    public FastValuation priceFull(BondTermSheet bond, double ytm) {
        FastSchedule s = CashFlowScheduleGenerator.generateFast(bond);
        int m = s.compoundingPeriodsPerYear();
        double base = 1.0 + ytm / m;
        if (base <= 0.0) {
            throw new IllegalArgumentException("Invalid yield " + ytm + " for frequency " + m);
        }
        double invBase = 1.0 / base;

        double[] periods = s.periodUnits();
        double[] amounts = s.cashAmounts();
        int n = s.count();

        double dirtySum = 0.0;
        double dirtyComp = 0.0;
        double weightedTimeSum = 0.0;
        double convexitySum = 0.0;

        double df = 0.0;
        for (int i = 0; i < n; i++) {
            double p = periods[i];
            if (i == 0 || (i & 3) == 0 || Math.abs((p - periods[i - 1]) - 1.0) > 1e-12) {
                df = Math.pow(base, -p);
            } else {
                df *= invBase;
            }
            double pv = amounts[i] * df;

            // Kahan compensated summation for clean summation parity on long schedules
            double y = pv - dirtyComp;
            double t = dirtySum + y;
            dirtyComp = (t - dirtySum) - y;
            dirtySum = t;

            weightedTimeSum += (p / m) * pv;
            convexitySum += p * (p + 1.0) * pv;
        }

        double accrued = s.accruedInterest();
        double clean = dirtySum - accrued;
        double macDur = dirtySum > 0.0 ? weightedTimeSum / dirtySum : 0.0;
        double modDur = macDur / base;
        double dv01 = modDur * dirtySum * 1e-4;
        double convexity = dirtySum > 0.0 ? convexitySum / (dirtySum * m * m * base * base) : 0.0;

        return new FastValuation(clean, accrued, dirtySum, macDur, modDur, dv01, convexity);
    }

    public double[] priceBatchClean(List<BondTermSheet> bonds, double[] ytms) {
        validateBatchInputs(bonds, ytms);
        double[] out = new double[bonds.size()];
        pool.invoke(new PricingTask(bonds, ytms, out, null, 0, bonds.size()));
        return out;
    }

    public BatchPricingOutput priceBatchWithLatency(List<BondTermSheet> bonds, double[] ytms) {
        validateBatchInputs(bonds, ytms);
        int size = bonds.size();
        double[] out = new double[size];
        long[] latencies = new long[size];
        long startNs = System.nanoTime();
        pool.invoke(new PricingTask(bonds, ytms, out, latencies, 0, size));
        long elapsedNs = System.nanoTime() - startNs;
        return new BatchPricingOutput(out, latencies, elapsedNs);
    }

    public double[] solveYtmBatch(List<BondTermSheet> bonds, double[] cleanPrices) {
        validateBatchInputs(bonds, cleanPrices);
        double[] ytms = new double[bonds.size()];
        pool.invoke(new YtmBatchTask(bonds, cleanPrices, ytms, 0, bonds.size()));
        return ytms;
    }

    static double priceCleanSchedule(FastSchedule s, double ytm) {
        return priceDirtySchedule(s, ytm) - s.accruedInterest();
    }

    static double priceDirtySchedule(FastSchedule s, double ytm) {
        int m = s.compoundingPeriodsPerYear();
        double base = 1.0 + ytm / m;
        if (base <= 0.0) {
            throw new IllegalArgumentException("Invalid yield " + ytm + " for frequency " + m);
        }
        double invBase = 1.0 / base;

        double[] periods = s.periodUnits();
        double[] amounts = s.cashAmounts();
        int n = s.count();

        double sum = 0.0;
        double comp = 0.0;
        double df = 0.0;
        for (int i = 0; i < n; i++) {
            double p = periods[i];
            if (i == 0 || (i & 3) == 0 || Math.abs((p - periods[i - 1]) - 1.0) > 1e-12) {
                df = Math.pow(base, -p);
            } else {
                df *= invBase;
            }
            double pv = amounts[i] * df;
            double y = pv - comp;
            double t = sum + y;
            comp = (t - sum) - y;
            sum = t;
        }
        return sum;
    }

    static void priceAndDerivativeSchedule(FastSchedule s, double ytm, double[] outPriceAndDeriv) {
        int m = s.compoundingPeriodsPerYear();
        double base = 1.0 + ytm / m;
        if (base <= 0.0) {
            outPriceAndDeriv[0] = Double.POSITIVE_INFINITY;
            outPriceAndDeriv[1] = Double.NEGATIVE_INFINITY;
            return;
        }
        double invBase = 1.0 / base;

        double[] periods = s.periodUnits();
        double[] amounts = s.cashAmounts();
        int n = s.count();

        double sum = 0.0;
        double comp = 0.0;
        double derivSum = 0.0;
        double df = 0.0;
        for (int i = 0; i < n; i++) {
            double p = periods[i];
            if (i == 0 || (i & 3) == 0 || Math.abs((p - periods[i - 1]) - 1.0) > 1e-12) {
                df = Math.pow(base, -p);
            } else {
                df *= invBase;
            }
            double pv = amounts[i] * df;
            double y = pv - comp;
            double t = sum + y;
            comp = (t - sum) - y;
            sum = t;
            derivSum -= p * pv;
        }
        outPriceAndDeriv[0] = sum;
        outPriceAndDeriv[1] = derivSum / (m * base);
    }

    private static void validateBatchInputs(List<BondTermSheet> bonds, double[] values) {
        Objects.requireNonNull(bonds, "bonds must not be null");
        Objects.requireNonNull(values, "values must not be null");
        if (bonds.size() != values.length) {
            throw new IllegalArgumentException(
                    "Mismatch between bonds size (" + bonds.size() + ") and values length (" + values.length + ")"
            );
        }
    }

    private static final class PricingTask extends RecursiveAction {
        private final List<BondTermSheet> bonds;
        private final double[] ytms;
        private final double[] out;
        private final long[] latenciesNs;
        private final int start;
        private final int end;

        PricingTask(List<BondTermSheet> bonds, double[] ytms, double[] out, long[] latenciesNs, int start, int end) {
            this.bonds = bonds;
            this.ytms = ytms;
            this.out = out;
            this.latenciesNs = latenciesNs;
            this.start = start;
            this.end = end;
        }

        @Override
        protected void compute() {
            int len = end - start;
            if (len <= SEQUENTIAL_THRESHOLD) {
                if (latenciesNs != null) {
                    for (int i = start; i < end; i++) {
                        long t0 = System.nanoTime();
                        FastSchedule s = CashFlowScheduleGenerator.generateFast(bonds.get(i));
                        out[i] = priceCleanSchedule(s, ytms[i]);
                        latenciesNs[i] = System.nanoTime() - t0;
                    }
                } else {
                    for (int i = start; i < end; i++) {
                        FastSchedule s = CashFlowScheduleGenerator.generateFast(bonds.get(i));
                        out[i] = priceCleanSchedule(s, ytms[i]);
                    }
                }
                return;
            }
            int mid = start + (len >>> 1);
            invokeAll(
                    new PricingTask(bonds, ytms, out, latenciesNs, start, mid),
                    new PricingTask(bonds, ytms, out, latenciesNs, mid, end)
            );
        }
    }

    private static final class YtmBatchTask extends RecursiveAction {
        private final List<BondTermSheet> bonds;
        private final double[] cleanPrices;
        private final double[] outYtms;
        private final int start;
        private final int end;

        YtmBatchTask(List<BondTermSheet> bonds, double[] cleanPrices, double[] outYtms, int start, int end) {
            this.bonds = bonds;
            this.cleanPrices = cleanPrices;
            this.outYtms = outYtms;
            this.start = start;
            this.end = end;
        }

        @Override
        protected void compute() {
            int len = end - start;
            if (len <= SEQUENTIAL_THRESHOLD) {
                for (int i = start; i < end; i++) {
                    outYtms[i] = YtmSolver.solveFast(bonds.get(i), cleanPrices[i]).ytm();
                }
                return;
            }
            int mid = start + (len >>> 1);
            invokeAll(
                    new YtmBatchTask(bonds, cleanPrices, outYtms, start, mid),
                    new YtmBatchTask(bonds, cleanPrices, outYtms, mid, end)
            );
        }
    }
}
