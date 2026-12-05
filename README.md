# Yubi High-Precision Bond Pricing Engine

A deterministic, dual-precision fixed-income pricing, Yield-to-Maturity (YTM), primary-issuance demand elasticity, and high-throughput parallel batch valuation engine written in **Java 21 LTS** using **Maven** and **Docker**.

## Architecture Overview

The engine separates **audit-grade arbitrary precision** from **parallel batch throughput** behind a shared day-count and cash-flow schedule core:

```text
com.yubi.bondpricer
├── model/       Immutable records & enums (BondTermSheet, CashFlow, Frequency, DayCountConvention, PricingResult, ElasticityResult)
├── daycount/    DayCountCalculator (ACT/ACT ICMA Rule 251, ACT/365 Fixed, ACT/360, 30/360 US EOM; exact BigDecimal + fast double paths)
├── schedule/    CashFlowScheduleGenerator (Annual, Semi-Annual, Quarterly, Zero-Coupon, short/long front & back stubs, Modified Following)
├── engine/
│   ├── ExactBondPricer   BigDecimal (DECIMAL128, HALF_EVEN) pricing, Accrued Interest, Macaulay/Modified Duration, DV01, Convexity
│   ├── FastBatchPricer   Primitive double + Kahan summation + ForkJoinPool parallel batch pricer (100k+ bonds, sub-ms p99)
│   └── YtmSolver         Safeguarded Newton-Raphson with Brent's Method fallback (exact closed-form for single-CF, -95% to +200%+ yields)
├── elasticity/  PriceElasticityEngine (Logit & Constant-Elasticity demand Q(P), point elasticity E_d, dR/dP, dR/dy, clearing optimization)
├── benchmark/   BenchmarkRunner (100k out-of-sample randomized portfolio, JIT warmup, throughput, p50/p95/p99 latency, exact-vs-fast parity)
└── Main         CLI entrypoint emitting tabular tables + structured JSON (--json, --bonds=<N>)
```

## Quick Start (One-Command Docker Execution)

Builds the project, executes the entire JUnit 5 + `jqwik` property-based test suite during Stage 1, and runs sample valuations, primary issuance elasticity, and the 100,000-bond benchmark in Stage 2:

```bash
docker build -t yubi-bond-pricer . && docker run --rm yubi-bond-pricer
```

For pure JSON output inside Docker:

```bash
docker run --rm yubi-bond-pricer --json
```

## Local Maven Build & Execution

Requires **Java 21 LTS** and **Maven 3.9+**:

```bash
# Run full unit, edge-case, and jqwik property-based test suite
mvn clean test

# Build shaded executable JAR and run end-to-end valuation + elasticity + 100k benchmark
mvn clean package && java -XX:+UseG1GC -Xms256m -Xmx1024m -jar target/yubi-bond-pricer.jar

# Optional CLI flags
java -jar target/yubi-bond-pricer.jar --json
java -jar target/yubi-bond-pricer.jar --bonds=100000
```

## Observed Sample Output

```text
[1] SAMPLE VALUATIONS & ANALYTICAL RISK METRICS (BigDecimal DECIMAL128, HALF_EVEN)
--------------------------------------------------------------------------------------------------------
Bond ID              YTM (%)         Clean    Accrued      Dirty   MacDur   ModDur     DV01    Convex   RT-YtmErr
SOV-10Y-ICMA             6.4500  1033.1162    15.0272  1048.1434   6.0776   5.8877   0.6171   43.3851    4.00e-35
CORP-5Y-30360-STUB       9.1000   979.1359     2.3611   981.4970   3.5750   3.4955   0.3431   14.4249    1.00e-35
ZERO-7Y-ACT365           7.2500   704.5798     0.0000   704.5798   5.0027   4.6646   0.3287   26.1074    0.00e+00
BUND-NEG-YIELD          -1.5000  1257.0447     0.0000  1257.0447   7.6503   7.7668   0.9763   69.8675    1.00e-35

[2] PRIMARY ISSUANCE PRICE ELASTICITY ANALYSIS (LOGIT BOOK-BUILDING CURVE)
--------------------------------------------------------------------------------------------------------
Bond: YUBI-NCD-5Y-PRIMARY | Benchmark Yield: 6.75% | Eval Yield: 8.25% (Spread: 150.0 bps) | Eval Price: 1000.0000
Demand Q(P): 598.69 | Point Elasticity E_d: -5.6184 | dR/dP: -2764.96 | dR/dy: 11143710.72
Optimal Clearing Price: 999.6096 | Optimal Clearing Yield: 8.2597% (150.97 bps) | Capped Proceeds: 599765.78

[3] 100,000-BOND PARALLEL BENCHMARK & DUAL-ENGINE PARITY REPORT
--------------------------------------------------------------------------------------------------------
Portfolio Size     : 100,000 out-of-sample bonds (Warmup: 15,000 | CPU Cores: 16)
Batch Wall Time    : 122.86 ms
Pricing Throughput : 813,957 bonds/sec
Per-Bond Latency   : p50 = 2.80 us | p95 = 11.20 us | p99 = 17.70 us | max = 13703.40 us
YTM Solve Rate     : 483,580 bonds/sec (10,000 bonds)
Exact vs Fast Parity (5000-bond stratified sample): maxError = 7.458e-11 | meanError = 2.197e-12 | PASS = true
Total CLI Wall Time: 2.14 s
```
