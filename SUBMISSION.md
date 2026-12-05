# Submission Header: Problem 1 - High-Precision Bond Pricing Engine

- **Candidate Name**: Abhishek Lohar
- **Institution & Roll Identifier**: VIT-AP University | 23BCE7356
- **GitHub Repository Link**: https://github.com/AbhiLohar/yubi-bond-pricer
- **Target Commit Hash**: 4fadbbf2a39543e2f6a73c087ad1126981629e13

## 1. Problem Definition
Institutional debt marketplaces require bond valuation systems that are simultaneously exact to accounting tolerances and fast enough for real-time portfolio risk and primary-issuance book building. Naive `double` pricers suffer ULP drift and penny-rounding leakage across long schedules, while pure arbitrary-precision loops miss latency SLAs at 100,000+ instruments. Similarly, naive Newton-Raphson YTM solvers diverge on negative yields, ultra-short maturities, or distressed yields above 150%.

## 2. Solution Approach with Usecase
We engineered a deterministic, dual-precision Java 21 LTS Bond Pricing Engine paired with a primary-issuance Demand Elasticity optimizer for Yubi's corporate NCD and sovereign marketplace:
- **Audit Valuation (`ExactBondPricer`)**: Computes Clean Price, Accrued Interest, Dirty Price, Macaulay/Modified Duration, DV01, and Convexity at `MathContext.DECIMAL128` (`HALF_EVEN`).
- **Batch Risk (`FastBatchPricer`)**: Mirrors schedule logic in primitive `double` + Kahan summation on `ForkJoinPool` for high-throughput mark-to-market.
- **Primary Issuance (`PriceElasticityEngine`)**: Models investor demand $Q(P)$ via Logit and Constant-Elasticity curves, computing point elasticity $E_d$, revenue sensitivities ($dR/dP$, $dR/dy$), and optimal clearing yield.

## 3. User Interface Design (CLI & structured JSON/tabular output)
The `Main` CLI entrypoint requires zero external services and emits two complementary formats:
- **Tabular Terminal Report**: Prints sample valuations (sovereign ICMA, quarterly 30/360 stub, zero-coupon ACT/365, and negative-yield bund), primary-issuance demand sensitivity across -100 to +100 bps shocks, and the 100,000-bond benchmark summary.
- **Structured JSON Output**: Emits full `DECIMAL128` valuations, demand curve points, and benchmark telemetry via Jackson (`--json` for JSON-only stdout, `--bonds=<N>` for batch size).

## 4. System Architecture & Technical Approach
`BondTermSheet` records enforce invariant validation and optional stub anchors (`firstCouponDate`, `penultimateCouponDate`). `DayCountCalculator` implements `ACT_ACT_ICMA` (ICMA Rule 251 notional periods + ISDA leap-year splits), `ACT_365_FIXED`, `ACT_360`, and `THIRTY_360_US` (SIA/ISDA February EOM rules). `CashFlowScheduleGenerator` builds regular and short/long front/back stub schedules with anchor-based month stepping (preventing day-of-month drift) and Modified Following payment adjustment. For fractional exponents in `ExactBondPricer`, a 56-digit working-precision $\exp(x \ln a)$ kernel uses power-of-2 reduction, `atanh` series, and range-reduced Taylor squaring before rounding outputs to 34-digit `DECIMAL128`. `YtmSolver` combines closed-form single-cash-flow solving with safeguarded Newton-Raphson (`rtsafe` bracketing over $(-m, +\infty)$) and Brent's Method fallback; `solveExact` seeds from `solveFast` (`1e-13`) and polishes in `BigDecimal` in 2-3 quadratic iterations.

## 5. Invariants, Concurrency & Edge Conditions
`FastBatchPricer` executes divide-and-conquer `RecursiveAction` splits (`threshold = 256`) on `ForkJoinPool` over immutable `BondTermSheet` records—guaranteeing lock-free thread safety. `InvariantPropertyTest` uses `jqwik` (1,000 tries per property) to verify: (1) strict price-yield monotonicity, (2) par-bond identity ($< 10^{-10}$), (3) round-trip `price(ytm(price(y)))` parity ($< 10^{-9}$), (4) exact-vs-fast engine parity ($< 10^{-6}$), (5) strictly positive convexity, and (6) zero penny-rounding leakage across cash-flow aggregation. `AdversarialEdgeCaseTest` tests -2% yields, +150%/+200% distressed yields, 1-day-to-maturity, 50-year quarterly (200-CF) bonds, zero-coupon bonds, short/long stubs, and Feb 29 maturities.

## 6. Empirical Benchmarks & Performance Metrics
Measured on Java 21.0.2 (16 cores, 15,000-bond warmup, 100,000 out-of-sample bonds):
- **Parallel Batch Pricing Throughput**: **813,957 bonds/sec** (**122.86 ms** wall time).
- **Per-Bond Latency**: **p50 = 2.80 µs**, **p95 = 11.20 µs**, **p99 = 17.70 µs**.
- **Parallel YTM Solve Throughput**: **483,580 bonds/sec** (10,000 bonds).
- **Dual-Engine Parity (5,000-bond sample)**: **maxError = 7.458e-11**, **meanError = 2.197e-12** (`PASS`).
- **Test Suite**: 20/20 tests passed (6,200 `jqwik` checks); CLI wall time **2.14 s**.

## 7. Trade-Off Analysis & Scalability Limits
Dual engines prevent sacrificing either auditability (`BigDecimal` avoids binary float representation drift and fractional-power truncation) or throughput (`double` primitives hit 2.8 µs median latency without `BigDecimal` heap churn). At 10x scale (1M+ bonds), `LocalDate` `ArrayList` allocations inside `generateFast` and `ForkJoinPool` memory bandwidth become primary bottlenecks. Remediation: reuse thread-local primitive epoch-day buffers and arrange bonds in Struct-of-Arrays (SoA) columnar buffers for SIMD vectorization.

## 8. AI Assistance Audit Log
**Tools Used:** Google Antigravity (Gemini) was used for initial scaffolding, test generation, and refactoring.
During `jqwik` falsification across 1,000 randomized bonds, two subtle issues emerged. First, `FastBatchPricer` initially refreshed `Math.pow(base, -p)` every 16 periods while stepping `df *= invBase`, accumulating ULP drift on 30-year deeply negative-yield bonds (`1.13e-6` error vs `ExactBondPricer`). Tightening the refresh stride to 4 steps (`(i & 3) == 0`) with Kahan summation lowered max parity error to `7.458e-11`. Second, `jqwik` shrunk an annual `THIRTY_360_US` bond (`2018-02-28` to `2020-02-28`), exposing SIA 30U/360 EOM asymmetry (`358/360`) when leap-year Feb 28 is non-EOM, guiding strict EOM and `ACT_ACT_ICMA` handling.
