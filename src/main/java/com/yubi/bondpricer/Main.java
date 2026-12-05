package com.yubi.bondpricer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.yubi.bondpricer.benchmark.BenchmarkRunner;
import com.yubi.bondpricer.benchmark.BenchmarkRunner.BenchmarkReport;
import com.yubi.bondpricer.elasticity.PriceElasticityEngine;
import com.yubi.bondpricer.elasticity.PriceElasticityEngine.DemandModel;
import com.yubi.bondpricer.elasticity.PriceElasticityEngine.DemandParameters;
import com.yubi.bondpricer.engine.ExactBondPricer;
import com.yubi.bondpricer.engine.YtmSolver;
import com.yubi.bondpricer.model.BondTermSheet;
import com.yubi.bondpricer.model.DayCountConvention;
import com.yubi.bondpricer.model.ElasticityResult;
import com.yubi.bondpricer.model.ElasticityResult.DemandCurvePoint;
import com.yubi.bondpricer.model.Frequency;
import com.yubi.bondpricer.model.PricingResult;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/**
 * CLI entrypoint executing:
 * 1. Sample fixed-income pricing &amp; risk metrics across representative structures
 * 2. Primary issuance price elasticity &amp; clearing optimization
 * 3. 100,000-bond parallel throughput benchmark &amp; dual-engine parity verification
 * 4. Structured JSON execution payload
 */
public final class Main {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public record SampleValuationRow(
            BondTermSheet termSheet,
            PricingResult pricing,
            BigDecimal solvedRoundTripYtm,
            BigDecimal roundTripYtmError
    ) {
    }

    public record ExecutionReport(
            List<SampleValuationRow> sampleValuations,
            ElasticityResult logitElasticity,
            ElasticityResult constantElasticity,
            BenchmarkReport benchmark,
            double totalWallClockSeconds
    ) {
    }

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.US);
        boolean jsonOnly = false;
        int bondCount = BenchmarkRunner.DEFAULT_BOND_COUNT;

        for (String arg : args) {
            if ("--json".equalsIgnoreCase(arg)) {
                jsonOnly = true;
            } else if (arg.startsWith("--bonds=")) {
                bondCount = Integer.parseInt(arg.substring("--bonds=".length()));
            }
        }

        long overallStartNs = System.nanoTime();

        ExactBondPricer exactPricer = new ExactBondPricer();
        PriceElasticityEngine elasticityEngine = new PriceElasticityEngine(exactPricer);
        BenchmarkRunner benchmarkRunner = new BenchmarkRunner();

        // 1. Sample Bond Pricing Suite
        List<SampleValuationRow> samples = runSamplePricing(exactPricer);

        // 2. Primary Issuance Elasticity Analysis (Logit & Constant Elasticity)
        BondTermSheet primaryNcd = BondTermSheet.builder()
                .bondId("YUBI-NCD-5Y-PRIMARY")
                .faceValue(new BigDecimal("1000"))
                .couponRate(new BigDecimal("0.0825"))
                .frequency(Frequency.SEMI_ANNUAL)
                .dayCountConvention(DayCountConvention.ACT_ACT_ICMA)
                .issueDate(LocalDate.of(2026, 1, 15))
                .settlementDate(LocalDate.of(2026, 1, 15))
                .maturityDate(LocalDate.of(2031, 1, 15))
                .build();

        BigDecimal benchmarkYield = new BigDecimal("0.0675");
        BigDecimal evaluatedYield = new BigDecimal("0.0825");
        BigDecimal refPrice = exactPricer.cleanPrice(primaryNcd, evaluatedYield);

        DemandParameters logitParams = DemandParameters.logit(
                benchmarkYield,
                refPrice,
                new BigDecimal("1000.0"), // 1,000 Cr addressable book
                new BigDecimal("600.0"),  // 600 Cr target issuance
                new BigDecimal("-0.40"),
                new BigDecimal("14.0")
        );
        ElasticityResult logitResult = elasticityEngine.analyze(
                primaryNcd, DemandModel.LOGIT, logitParams, evaluatedYield
        );

        DemandParameters isoParams = DemandParameters.constantElasticity(
                benchmarkYield,
                refPrice,
                new BigDecimal("650.0"),
                new BigDecimal("600.0"),
                new BigDecimal("2.20")
        );
        ElasticityResult isoResult = elasticityEngine.analyze(
                primaryNcd, DemandModel.CONSTANT_ELASTICITY, isoParams, evaluatedYield
        );

        // 3. 100k-Bond Benchmark Suite
        BenchmarkReport benchmarkReport = benchmarkRunner.run(bondCount);

        double wallClockSeconds = (System.nanoTime() - overallStartNs) / 1_000_000_000.0;
        ExecutionReport report = new ExecutionReport(
                samples,
                logitResult,
                isoResult,
                benchmarkReport,
                wallClockSeconds
        );

        if (jsonOnly) {
            System.out.println(MAPPER.writeValueAsString(report));
            return;
        }

        printTabularReport(report);
    }

    private static List<SampleValuationRow> runSamplePricing(ExactBondPricer pricer) {
        BondTermSheet sov10y = BondTermSheet.builder()
                .bondId("SOV-10Y-ICMA")
                .faceValue(new BigDecimal("1000"))
                .couponRate(new BigDecimal("0.0700"))
                .frequency(Frequency.SEMI_ANNUAL)
                .dayCountConvention(DayCountConvention.ACT_ACT_ICMA)
                .issueDate(LocalDate.of(2024, 2, 29))
                .settlementDate(LocalDate.of(2026, 5, 18))
                .maturityDate(LocalDate.of(2034, 2, 28))
                .build();

        BondTermSheet corpStub = BondTermSheet.builder()
                .bondId("CORP-5Y-30360-STUB")
                .faceValue(new BigDecimal("1000"))
                .couponRate(new BigDecimal("0.0850"))
                .frequency(Frequency.QUARTERLY)
                .dayCountConvention(DayCountConvention.THIRTY_360_US)
                .issueDate(LocalDate.of(2025, 1, 15))
                .firstCouponDate(LocalDate.of(2025, 6, 30))
                .settlementDate(LocalDate.of(2026, 4, 10))
                .maturityDate(LocalDate.of(2030, 6, 30))
                .build();

        BondTermSheet zeroCoupon = BondTermSheet.builder()
                .bondId("ZERO-7Y-ACT365")
                .faceValue(new BigDecimal("1000"))
                .couponRate(BigDecimal.ZERO)
                .frequency(Frequency.ZERO_COUPON)
                .dayCountConvention(DayCountConvention.ACT_365_FIXED)
                .issueDate(LocalDate.of(2024, 1, 10))
                .settlementDate(LocalDate.of(2026, 1, 10))
                .maturityDate(LocalDate.of(2031, 1, 10))
                .build();

        BondTermSheet negYieldStress = BondTermSheet.builder()
                .bondId("BUND-NEG-YIELD")
                .faceValue(new BigDecimal("1000"))
                .couponRate(new BigDecimal("0.0150"))
                .frequency(Frequency.ANNUAL)
                .dayCountConvention(DayCountConvention.ACT_ACT_ICMA)
                .issueDate(LocalDate.of(2024, 6, 15))
                .settlementDate(LocalDate.of(2026, 6, 15))
                .maturityDate(LocalDate.of(2034, 6, 15))
                .build();

        return List.of(
                evaluateSample(pricer, sov10y, new BigDecimal("0.0645")),
                evaluateSample(pricer, corpStub, new BigDecimal("0.0910")),
                evaluateSample(pricer, zeroCoupon, new BigDecimal("0.0725")),
                evaluateSample(pricer, negYieldStress, new BigDecimal("-0.0150"))
        );
    }

    private static SampleValuationRow evaluateSample(ExactBondPricer pricer, BondTermSheet bond, BigDecimal ytm) {
        PricingResult result = pricer.price(bond, ytm);
        BigDecimal solvedYtm = YtmSolver.solveExact(bond, result.cleanPrice()).ytm();
        BigDecimal ytmErr = solvedYtm.subtract(ytm).abs();
        return new SampleValuationRow(bond, result, solvedYtm, ytmErr);
    }

    private static void printTabularReport(ExecutionReport report) throws Exception {
        System.out.println("========================================================================================================");
        System.out.println("  YUBI HIGH-PRECISION BOND PRICING ENGINE (JAVA 21 LTS | DUAL-PRECISION DECIMAL128 + FORKJOINPOOL)");
        System.out.println("========================================================================================================");
        System.out.println();

        System.out.println("[1] SAMPLE VALUATIONS & ANALYTICAL RISK METRICS (BigDecimal DECIMAL128, HALF_EVEN)");
        System.out.println("--------------------------------------------------------------------------------------------------------");
        System.out.printf("%-20s %-10s %10s %10s %10s %8s %8s %8s %9s %11s%n",
                "Bond ID", "YTM (%)", "Clean", "Accrued", "Dirty", "MacDur", "ModDur", "DV01", "Convex", "RT-YtmErr");
        for (SampleValuationRow row : report.sampleValuations()) {
            PricingResult p = row.pricing();
            System.out.printf("%-20s %10s %10s %10s %10s %8s %8s %8s %9s %11.2e%n",
                    p.bondId(),
                    fmt(p.ytm().multiply(BigDecimal.valueOf(100)), 4),
                    fmt(p.cleanPrice(), 4),
                    fmt(p.accruedInterest(), 4),
                    fmt(p.dirtyPrice(), 4),
                    fmt(p.macaulayDuration(), 4),
                    fmt(p.modifiedDuration(), 4),
                    fmt(p.dv01(), 4),
                    fmt(p.convexity(), 4),
                    row.roundTripYtmError().doubleValue());
        }
        System.out.println();

        ElasticityResult logit = report.logitElasticity();
        System.out.println("[2] PRIMARY ISSUANCE PRICE ELASTICITY ANALYSIS (LOGIT BOOK-BUILDING CURVE)");
        System.out.println("--------------------------------------------------------------------------------------------------------");
        System.out.printf("Bond: %s | Benchmark Yield: %s%% | Eval Yield: %s%% (Spread: %s bps) | Eval Price: %s%n",
                logit.bondId(),
                fmt(logit.benchmarkYield().multiply(BigDecimal.valueOf(100)), 2),
                fmt(logit.evaluatedYield().multiply(BigDecimal.valueOf(100)), 2),
                fmt(logit.yieldSpreadBps(), 1),
                fmt(logit.evaluatedPrice(), 4));
        System.out.printf("Demand Q(P): %s | Point Elasticity E_d: %s | dR/dP: %s | dR/dy: %s%n",
                fmt(logit.demandQuantity(), 2),
                fmt(logit.pointElasticity(), 4),
                fmt(logit.revenuePriceSensitivity(), 2),
                fmt(logit.revenueYieldSensitivity(), 2));
        System.out.printf("Optimal Clearing Price: %s | Optimal Clearing Yield: %s%% (%s bps) | Capped Proceeds: %s%n",
                fmt(logit.optimalClearingPrice(), 4),
                fmt(logit.optimalClearingYield().multiply(BigDecimal.valueOf(100)), 4),
                fmt(logit.optimalYieldSpreadBps(), 2),
                fmt(logit.optimalRevenue(), 2));
        System.out.println("Demand Schedule Across Yield Shocks:");
        System.out.printf("  %12s %10s %12s %12s %12s %14s%n",
                "Spread(bps)", "Yield(%)", "Price", "Demand Q(P)", "Elasticity", "Proceeds R(P)");
        for (DemandCurvePoint pt : logit.curvePoints()) {
            System.out.printf("  %12s %10s %12s %12s %12s %14s%n",
                    fmt(pt.spreadBps(), 1),
                    fmt(pt.yield().multiply(BigDecimal.valueOf(100)), 3),
                    fmt(pt.price(), 4),
                    fmt(pt.demandQuantity(), 2),
                    fmt(pt.pointElasticity(), 4),
                    fmt(pt.revenue(), 2));
        }
        System.out.println();

        BenchmarkReport b = report.benchmark();
        System.out.println("[3] 100,000-BOND PARALLEL BENCHMARK & DUAL-ENGINE PARITY REPORT");
        System.out.println("--------------------------------------------------------------------------------------------------------");
        System.out.printf("Portfolio Size     : %,d out-of-sample bonds (Warmup: %,d | CPU Cores: %d)%n",
                b.bondCount(), b.warmupCount(), b.processors());
        System.out.printf("Batch Wall Time    : %.2f ms%n", b.totalElapsedMs());
        System.out.printf("Pricing Throughput : %,.0f bonds/sec%n", b.throughputBondsPerSec());
        System.out.printf("Per-Bond Latency   : p50 = %.2f us | p95 = %.2f us | p99 = %.2f us | max = %.2f us%n",
                b.p50LatencyUs(), b.p95LatencyUs(), b.p99LatencyUs(), b.maxLatencyUs());
        System.out.printf("YTM Solve Rate     : %,.0f bonds/sec (%,d bonds)%n",
                b.ytmThroughputBondsPerSec(), b.ytmBatchCount());
        System.out.printf("Exact vs Fast Parity (%d-bond stratified sample): maxError = %.3e | meanError = %.3e | PASS = %s%n",
                b.paritySampleSize(), b.maxParityError(), b.meanParityError(), b.parityPassed());
        System.out.printf("Total CLI Wall Time: %.2f s%n", report.totalWallClockSeconds());
        System.out.println();

        System.out.println("[4] STRUCTURED JSON SUMMARY");
        System.out.println("--------------------------------------------------------------------------------------------------------");
        System.out.println(MAPPER.writeValueAsString(report));
    }

    private static String fmt(BigDecimal val, int scale) {
        return val.setScale(scale, RoundingMode.HALF_EVEN).toPlainString();
    }
}
