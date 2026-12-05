package com.yubi.bondpricer.benchmark;

import com.yubi.bondpricer.engine.ExactBondPricer;
import com.yubi.bondpricer.engine.FastBatchPricer;
import com.yubi.bondpricer.engine.FastBatchPricer.BatchPricingOutput;
import com.yubi.bondpricer.model.BondTermSheet;
import com.yubi.bondpricer.model.DayCountConvention;
import com.yubi.bondpricer.model.Frequency;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.stream.IntStream;

/**
 * Generates 100,000 randomized out-of-sample heterogeneous bonds, warms up the JVM,
 * measures parallel throughput and per-bond latency percentiles (p50/p95/p99 in microseconds),
 * and verifies numerical parity between {@link FastBatchPricer} and {@link ExactBondPricer}.
 */
public final class BenchmarkRunner {

    public static final int DEFAULT_BOND_COUNT = 100_000;
    private static final int WARMUP_BOND_COUNT = 15_000;
    private static final int DEFAULT_PARITY_SAMPLE_SIZE = 5_000;
    private static final double PARITY_TOLERANCE = 1e-6;

    public record BenchmarkReport(
            int bondCount,
            int warmupCount,
            int processors,
            double totalElapsedMs,
            double throughputBondsPerSec,
            double p50LatencyUs,
            double p95LatencyUs,
            double p99LatencyUs,
            double maxLatencyUs,
            int ytmBatchCount,
            double ytmThroughputBondsPerSec,
            int paritySampleSize,
            double maxParityError,
            double meanParityError,
            boolean parityPassed,
            double portfolioPriceChecksum
    ) {
    }

    public record GeneratedPortfolio(List<BondTermSheet> bonds, double[] yields) {
    }

    public BenchmarkReport runDefault() {
        return run(DEFAULT_BOND_COUNT);
    }

    public BenchmarkReport run(int bondCount) {
        if (bondCount <= 0) {
            throw new IllegalArgumentException("bondCount must be strictly positive");
        }

        GeneratedPortfolio warmup = generateOutOfSamplePortfolio(WARMUP_BOND_COUNT, 0xCAFEBABE_1234L);
        GeneratedPortfolio portfolio = generateOutOfSamplePortfolio(bondCount, 0x5955_4249_2026L);

        FastBatchPricer fastPricer = new FastBatchPricer();
        ExactBondPricer exactPricer = new ExactBondPricer();

        // JVM Warmup passes so C2 JIT optimizes both pricing and YTM loops
        double warmupSink = 0.0;
        for (int pass = 0; pass < 3; pass++) {
            double[] wPrices = fastPricer.priceBatchClean(warmup.bonds(), warmup.yields());
            warmupSink += wPrices[pass % wPrices.length];
            double[] wYtms = fastPricer.solveYtmBatch(
                    warmup.bonds().subList(0, Math.min(2_000, warmup.bonds().size())),
                    Arrays.copyOf(wPrices, Math.min(2_000, warmup.bonds().size()))
            );
            warmupSink += wYtms[0];
        }

        // 1. Pure parallel batch throughput pass (no per-bond nanoTime overhead)
        long tStartNs = System.nanoTime();
        double[] cleanPrices = fastPricer.priceBatchClean(portfolio.bonds(), portfolio.yields());
        long pureElapsedNs = System.nanoTime() - tStartNs;

        double checksum = warmupSink * 0.0;
        for (double p : cleanPrices) {
            checksum += p;
        }
        double totalElapsedMs = pureElapsedNs / 1_000_000.0;
        double throughputBondsPerSec = bondCount / (pureElapsedNs / 1_000_000_000.0);

        // 2. Per-bond latency distribution pass (microseconds)
        BatchPricingOutput latencyPass = fastPricer.priceBatchWithLatency(portfolio.bonds(), portfolio.yields());
        long[] sortedNs = latencyPass.perBondLatenciesNs().clone();
        Arrays.sort(sortedNs);
        double p50Us = percentileUs(sortedNs, 0.50);
        double p95Us = percentileUs(sortedNs, 0.95);
        double p99Us = percentileUs(sortedNs, 0.99);
        double maxUs = sortedNs[sortedNs.length - 1] / 1_000.0;

        // 3. YTM batch solving throughput on 10,000 bonds
        int ytmCount = Math.min(10_000, bondCount);
        List<BondTermSheet> ytmBonds = portfolio.bonds().subList(0, ytmCount);
        double[] ytmTargetPrices = Arrays.copyOf(cleanPrices, ytmCount);
        long ytmStartNs = System.nanoTime();
        double[] solvedYtms = fastPricer.solveYtmBatch(ytmBonds, ytmTargetPrices);
        long ytmElapsedNs = System.nanoTime() - ytmStartNs;
        checksum += solvedYtms[0] * 0.0;
        double ytmThroughput = ytmCount / (ytmElapsedNs / 1_000_000_000.0);

        // 4. Stratified parity check: FastBatchPricer vs ExactBondPricer (BigDecimal DECIMAL128)
        int parityCount = Math.min(DEFAULT_PARITY_SAMPLE_SIZE, bondCount);
        int stride = Math.max(1, bondCount / parityCount);
        double[] errors = IntStream.range(0, parityCount).parallel().mapToDouble(idx -> {
            int bondIdx = (idx * stride) % bondCount;
            BondTermSheet bond = portfolio.bonds().get(bondIdx);
            double y = portfolio.yields()[bondIdx];
            BigDecimal exactClean = exactPricer.price(bond, BigDecimal.valueOf(y)).cleanPrice();
            double fastClean = cleanPrices[bondIdx];
            return Math.abs(exactClean.doubleValue() - fastClean);
        }).toArray();

        double maxParityError = 0.0;
        double sumParityError = 0.0;
        for (double err : errors) {
            sumParityError += err;
            if (err > maxParityError) {
                maxParityError = err;
            }
        }
        double meanParityError = sumParityError / errors.length;
        boolean parityPassed = maxParityError < PARITY_TOLERANCE;

        return new BenchmarkReport(
                bondCount,
                WARMUP_BOND_COUNT,
                Runtime.getRuntime().availableProcessors(),
                totalElapsedMs,
                throughputBondsPerSec,
                p50Us,
                p95Us,
                p99Us,
                maxUs,
                ytmCount,
                ytmThroughput,
                parityCount,
                maxParityError,
                meanParityError,
                parityPassed,
                checksum
        );
    }

    public static GeneratedPortfolio generateOutOfSamplePortfolio(int count, long seed) {
        SplittableRandom rng = new SplittableRandom(seed);
        List<BondTermSheet> bonds = new ArrayList<>(count);
        double[] yields = new double[count];

        Frequency[] freqs = Frequency.values();
        DayCountConvention[] conventions = DayCountConvention.values();
        LocalDate baseIssue = LocalDate.of(2020, 1, 15);

        for (int i = 0; i < count; i++) {
            Frequency freq = freqs[rng.nextInt(freqs.length)];
            DayCountConvention dcc = conventions[rng.nextInt(conventions.length)];

            int issueOffsetDays = rng.nextInt(0, 1500);
            LocalDate issueDate = baseIssue.plusDays(issueOffsetDays);

            int tenorMonths = rng.nextInt(6, 361); // 6 months to 30 years
            LocalDate maturityDate = issueDate.plusMonths(tenorMonths);

            long totalDays = java.time.temporal.ChronoUnit.DAYS.between(issueDate, maturityDate);
            long settleOffset = rng.nextLong(0, Math.max(1, totalDays - 1));
            LocalDate settlementDate = issueDate.plusDays(settleOffset);

            double face = 100.0 * rng.nextInt(1, 101); // 100 to 10,000
            double couponRate = (freq == Frequency.ZERO_COUPON)
                    ? 0.0
                    : Math.round(rng.nextDouble(0.005, 0.14) * 10_000.0) / 10_000.0;

            double yield = Math.round(rng.nextDouble(-0.02, 0.25) * 10_000.0) / 10_000.0;

            bonds.add(BondTermSheet.builder()
                    .bondId("BENCH-" + i)
                    .faceValue(BigDecimal.valueOf(face))
                    .couponRate(BigDecimal.valueOf(couponRate))
                    .frequency(freq)
                    .dayCountConvention(dcc)
                    .issueDate(issueDate)
                    .settlementDate(settlementDate)
                    .maturityDate(maturityDate)
                    .adjustPaymentDates(rng.nextBoolean())
                    .endOfMonthRule(true)
                    .build());
            yields[i] = yield;
        }

        return new GeneratedPortfolio(bonds, yields);
    }

    private static double percentileUs(long[] sortedNs, double quantile) {
        if (sortedNs.length == 0) {
            return 0.0;
        }
        int idx = (int) Math.min(sortedNs.length - 1, Math.floor(quantile * (sortedNs.length - 1)));
        return sortedNs[idx] / 1_000.0;
    }
}
