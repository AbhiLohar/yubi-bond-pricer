package com.yubi.bondpricer;

import com.yubi.bondpricer.daycount.DayCountCalculator;
import com.yubi.bondpricer.elasticity.PriceElasticityEngine;
import com.yubi.bondpricer.elasticity.PriceElasticityEngine.DemandMetrics;
import com.yubi.bondpricer.elasticity.PriceElasticityEngine.DemandModel;
import com.yubi.bondpricer.elasticity.PriceElasticityEngine.DemandParameters;
import com.yubi.bondpricer.engine.ExactBondPricer;
import com.yubi.bondpricer.engine.FastBatchPricer;
import com.yubi.bondpricer.engine.YtmSolver;
import com.yubi.bondpricer.model.BondTermSheet;
import com.yubi.bondpricer.model.CashFlow;
import com.yubi.bondpricer.model.DayCountConvention;
import com.yubi.bondpricer.model.Frequency;
import com.yubi.bondpricer.model.PricingResult;
import com.yubi.bondpricer.schedule.CashFlowScheduleGenerator;
import com.yubi.bondpricer.schedule.CashFlowScheduleGenerator.CashFlowSchedule;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Property-based mathematical verification across 1,000+ randomized bonds per invariant.
 */
class InvariantPropertyTest {

    private static final ExactBondPricer EXACT_PRICER = new ExactBondPricer();
    private static final FastBatchPricer FAST_PRICER = new FastBatchPricer();
    private static final PriceElasticityEngine ELASTICITY_ENGINE = new PriceElasticityEngine(EXACT_PRICER);

    record RandomBondInput(BondTermSheet bond, double ytm1, double ytm2) {
    }

    record ParBondInput(BondTermSheet bond, BigDecimal rate) {
    }

    @Provide
    Arbitrary<RandomBondInput> randomBonds() {
        Arbitrary<Frequency> freqs = Arbitraries.of(Frequency.values());
        Arbitrary<DayCountConvention> dccs = Arbitraries.of(DayCountConvention.values());
        Arbitrary<Integer> issueYear = Arbitraries.integers().between(2015, 2026);
        Arbitrary<Integer> issueMonth = Arbitraries.integers().between(1, 12);
        Arbitrary<Integer> issueDay = Arbitraries.integers().between(1, 28);
        Arbitrary<Integer> tenorMonths = Arbitraries.integers().between(3, 360);
        Arbitrary<Double> settleRatio = Arbitraries.doubles().between(0.0, 0.96);
        Arbitrary<Integer> faceUnits = Arbitraries.integers().between(1, 100); // 100 to 10,000
        Arbitrary<Integer> couponBps = Arbitraries.integers().between(10, 1500);
        Arbitrary<Integer> y1Bps = Arbitraries.integers().between(-1500, 15000); // -15% to +150%
        Arbitrary<Integer> deltaBps = Arbitraries.integers().between(1, 5000);
        Arbitrary<Boolean> adjustDates = Arbitraries.of(true, false);

        return Combinators.combine(freqs, dccs, issueYear, issueMonth, issueDay, tenorMonths, settleRatio, faceUnits)
                .flatAs((freq, dcc, yr, mo, dy, tenor, sRatio, fUnits) ->
                        Combinators.combine(couponBps, y1Bps, deltaBps, adjustDates)
                                .as((cBps, y1, dY, adj) -> {
                                    LocalDate issue = LocalDate.of(yr, mo, dy);
                                    LocalDate maturity = issue.plusMonths(tenor);
                                    long totalDays = ChronoUnit.DAYS.between(issue, maturity);
                                    long offset = Math.min(totalDays - 2, Math.max(0, (long) (totalDays * sRatio)));
                                    LocalDate settle = issue.plusDays(offset);
                                    BigDecimal face = BigDecimal.valueOf(fUnits * 100L);
                                    BigDecimal coupon = (freq == Frequency.ZERO_COUPON)
                                            ? BigDecimal.ZERO
                                            : BigDecimal.valueOf(cBps).divide(BigDecimal.valueOf(10_000L), MathContext.DECIMAL128);

                                    BondTermSheet bond = BondTermSheet.builder()
                                            .bondId("PROP-" + yr + "-" + tenor)
                                            .faceValue(face)
                                            .couponRate(coupon)
                                            .frequency(freq)
                                            .dayCountConvention(dcc)
                                            .issueDate(issue)
                                            .settlementDate(settle)
                                            .maturityDate(maturity)
                                            .adjustPaymentDates(adj)
                                            .endOfMonthRule(true)
                                            .build();

                                    double rate1 = y1 / 10_000.0;
                                    double rate2 = (y1 + dY) / 10_000.0;
                                    return new RandomBondInput(bond, rate1, rate2);
                                })
                );
    }

    @Provide
    Arbitrary<ParBondInput> parBondsOnCouponDate() {
        Arbitrary<Frequency> freqs = Arbitraries.of(Frequency.ANNUAL, Frequency.SEMI_ANNUAL, Frequency.QUARTERLY);
        Arbitrary<DayCountConvention> dccs = Arbitraries.of(DayCountConvention.ACT_ACT_ICMA, DayCountConvention.THIRTY_360_US);
        Arbitrary<Integer> year = Arbitraries.integers().between(2018, 2026);
        Arbitrary<Integer> month = Arbitraries.integers().between(1, 12);
        // Days 1..27 avoid Feb 28 EOM asymmetry in 30/360 US when EOM rule is disabled; ACT/ACT ICMA EOM is verified in AdversarialEdgeCaseTest
        Arbitrary<Integer> day = Arbitraries.integers().between(1, 27);
        Arbitrary<Integer> totalPeriods = Arbitraries.integers().between(2, 40);
        Arbitrary<Double> settlePeriodFraction = Arbitraries.doubles().between(0.0, 0.99);
        Arbitrary<Integer> faceUnits = Arbitraries.integers().between(1, 1000);
        Arbitrary<Integer> rateBps = Arbitraries.integers().between(25, 1800);

        return Combinators.combine(freqs, dccs, year, month, day, totalPeriods, settlePeriodFraction, faceUnits)
                .flatAs((freq, dcc, yr, mo, dy, periods, spf, fUnits) ->
                        rateBps.map(rBps -> {
                            int months = freq.monthsPerPeriod();
                            LocalDate issue = LocalDate.of(yr, mo, dy);
                            LocalDate maturity = issue.plusMonths((long) periods * months);
                            int settledIdx = Math.min(periods - 1, (int) (periods * spf));
                            LocalDate settle = issue.plusMonths((long) settledIdx * months);
                            BigDecimal rate = BigDecimal.valueOf(rBps).divide(BigDecimal.valueOf(10_000L), MathContext.DECIMAL128);
                            BondTermSheet bond = BondTermSheet.builder()
                                    .bondId("PAR-" + freq + "-" + settledIdx)
                                    .faceValue(BigDecimal.valueOf(fUnits * 100L))
                                    .couponRate(rate)
                                    .frequency(freq)
                                    .dayCountConvention(dcc)
                                    .issueDate(issue)
                                    .settlementDate(settle)
                                    .maturityDate(maturity)
                                    .adjustPaymentDates(true)
                                    .endOfMonthRule(false)
                                    .build();
                            return new ParBondInput(bond, rate);
                        })
                );
    }

    /**
     * Invariant 1: Strict Price-Yield Monotonicity: if y1 < y2, then P(y1) > P(y2).
     */
    @Property(tries = 1000)
    void strictPriceYieldMonotonicity(@ForAll("randomBonds") RandomBondInput input) {
        PricingResult p1 = EXACT_PRICER.price(input.bond(), input.ytm1());
        PricingResult p2 = EXACT_PRICER.price(input.bond(), input.ytm2());

        assertTrue(p1.dirtyPrice().compareTo(p2.dirtyPrice()) > 0,
                "Dirty price must strictly decrease as yield increases");
        assertTrue(p1.cleanPrice().compareTo(p2.cleanPrice()) > 0,
                "Clean price must strictly decrease as yield increases");

        double fast1 = FAST_PRICER.priceClean(input.bond(), input.ytm1());
        double fast2 = FAST_PRICER.priceClean(input.bond(), input.ytm2());
        assertTrue(fast1 > fast2, "Fast engine must preserve strict price-yield monotonicity");
    }

    /**
     * Invariant 2: Par Bond Identity: when coupon rate == YTM on a coupon date, Clean Price == Face Value within 1e-10.
     */
    @Property(tries = 1000)
    void parBondIdentity(@ForAll("parBondsOnCouponDate") ParBondInput input) {
        PricingResult result = EXACT_PRICER.price(input.bond(), input.rate());
        BigDecimal exactDiff = result.cleanPrice().subtract(input.bond().faceValue()).abs();
        assertTrue(exactDiff.doubleValue() < 1e-10,
                "Par bond clean price diverged from face value by " + exactDiff);
        assertEquals(0, BigDecimal.ZERO.compareTo(result.accruedInterest()),
                "Accrued interest must be zero on coupon date");

        double fastClean = FAST_PRICER.priceClean(input.bond(), input.rate().doubleValue());
        double faceVal = input.bond().faceValue().doubleValue();
        double fastRelDiff = Math.abs(fastClean - faceVal) / faceVal;
        assertTrue(fastRelDiff < 1e-13, "Fast par bond relative error diverged by " + fastRelDiff);
    }

    /**
     * Invariant 3: Round-Trip Parity: price(ytm(price(y))) == price(y) within 1e-9.
     */
    @Property(tries = 1000)
    void roundTripPriceYtmParity(@ForAll("randomBonds") RandomBondInput input) {
        BigDecimal y = BigDecimal.valueOf(input.ytm1());
        PricingResult initial = EXACT_PRICER.price(input.bond(), y);
        BigDecimal solvedYtm = YtmSolver.solveExact(input.bond(), initial.cleanPrice()).ytm();
        BigDecimal roundTripPrice = EXACT_PRICER.cleanPrice(input.bond(), solvedYtm);

        BigDecimal exactErr = roundTripPrice.subtract(initial.cleanPrice()).abs();
        assertTrue(exactErr.doubleValue() < 1e-9,
                "Exact round-trip price error exceeded 1e-9: " + exactErr + " for " + input.bond());

        double fastP0 = FAST_PRICER.priceClean(input.bond(), input.ytm1());
        double fastYtm = YtmSolver.solveFast(input.bond(), fastP0).ytm();
        double fastP1 = FAST_PRICER.priceClean(input.bond(), fastYtm);
        double fastErr = Math.abs(fastP1 - fastP0);
        double fastRelErr = fastErr / Math.max(1.0, Math.abs(fastP0));
        assertTrue(fastErr < 1e-9 || fastRelErr < 1e-12,
                "Fast round-trip price error exceeded tolerance: abs=" + fastErr + ", rel=" + fastRelErr);
    }

    /**
     * Invariant 4: Exact vs. Fast Engine Parity: |ExactPrice - FastPrice| < 1e-6 across random portfolios.
     */
    @Property(tries = 1000)
    void exactVsFastEngineParity(@ForAll("randomBonds") RandomBondInput input) {
        PricingResult exact = EXACT_PRICER.price(input.bond(), input.ytm1());
        double fastClean = FAST_PRICER.priceClean(input.bond(), input.ytm1());
        double absDiff = Math.abs(exact.cleanPrice().doubleValue() - fastClean);
        assertTrue(absDiff < 1e-6,
                "Exact vs Fast price parity violated: diff=" + absDiff + ", exact=" + exact.cleanPrice() + ", fast=" + fastClean);
    }

    /**
     * Invariant 5: Positive Convexity for all option-free positive cash-flow bonds.
     */
    @Property(tries = 1000)
    void positiveConvexity(@ForAll("randomBonds") RandomBondInput input) {
        PricingResult result = EXACT_PRICER.price(input.bond(), input.ytm1());
        assertTrue(result.convexity().compareTo(BigDecimal.ZERO) > 0,
                "Option-free positive cash-flow bond must have strictly positive convexity, got " + result.convexity());

        // Also check discrete Jensen midpoint convexity: 0.5*(P(y-dy) + P(y+dy)) > P(y)
        double dy = 0.005; // 50 bps
        double m = input.bond().frequency().compoundingPeriodsPerYear();
        if (input.ytm1() - dy > -0.9 * m) {
            BigDecimal pDown = EXACT_PRICER.dirtyPrice(input.bond(), BigDecimal.valueOf(input.ytm1() - dy));
            BigDecimal pUp = EXACT_PRICER.dirtyPrice(input.bond(), BigDecimal.valueOf(input.ytm1() + dy));
            BigDecimal avg = pDown.add(pUp).divide(BigDecimal.valueOf(2L), MathContext.DECIMAL128);
            assertTrue(avg.compareTo(result.dirtyPrice()) > 0,
                    "Price-yield curve must be strictly convex");
        }
    }

    /**
     * Invariant 6: Zero penny-rounding leakage in cash-flow aggregation.
     */
    @Property(tries = 1000)
    void zeroPennyRoundingLeakage(@ForAll("randomBonds") RandomBondInput input) {
        BondTermSheet bond = input.bond();
        CashFlowSchedule schedule = CashFlowScheduleGenerator.generate(bond);
        List<CashFlow> flows = schedule.cashFlows();

        BigDecimal sumCoupons = BigDecimal.ZERO;
        BigDecimal sumPrincipals = BigDecimal.ZERO;
        BigDecimal sumTotals = BigDecimal.ZERO;
        BigDecimal sumAccrualFractions = BigDecimal.ZERO;

        for (CashFlow cf : flows) {
            assertEquals(0, cf.couponAmount().add(cf.principalAmount(), MathContext.DECIMAL128)
                    .compareTo(cf.totalAmount().round(MathContext.DECIMAL128)));
            sumCoupons = sumCoupons.add(cf.couponAmount(), MathContext.DECIMAL128);
            sumPrincipals = sumPrincipals.add(cf.principalAmount(), MathContext.DECIMAL128);
            sumTotals = sumTotals.add(cf.totalAmount(), MathContext.DECIMAL128);
            sumAccrualFractions = sumAccrualFractions.add(cf.accrualFraction(), MathContext.DECIMAL128);
        }

        // Principal aggregation equals Face Value identically
        assertTrue(sumPrincipals.subtract(bond.faceValue()).abs().doubleValue() < 1e-24);

        // Coupon aggregation matches F * c * sum(alpha) without penny truncation drift
        if (bond.frequency() != Frequency.ZERO_COUPON) {
            BigDecimal expectedCoupons = bond.faceValue()
                    .multiply(bond.couponRate(), MathContext.DECIMAL128)
                    .multiply(sumAccrualFractions, MathContext.DECIMAL128);
            assertTrue(sumCoupons.subtract(expectedCoupons).abs().doubleValue() < 1e-22,
                    "Coupon aggregation leakage detected: " + sumCoupons + " vs " + expectedCoupons);
        }

        // Total cash-flow sum matches schedule aggregate
        assertTrue(sumTotals.subtract(schedule.totalUndiscountedCashFlows()).abs().doubleValue() < 1e-22);

        // Clean + Accrued == Dirty with zero rounding gap
        PricingResult priced = EXACT_PRICER.price(bond, BigDecimal.valueOf(input.ytm1()));
        BigDecimal reconDirty = priced.cleanPrice().add(priced.accruedInterest(), MathContext.DECIMAL128);
        assertTrue(reconDirty.subtract(priced.dirtyPrice()).abs().doubleValue() < 1e-22);
    }

    @Property(tries = 200)
    void elasticityCurveMonotonicityAndDerivativeIdentity(
            @ForAll("randomPrices") double price
    ) {
        DemandParameters params = DemandParameters.logit(
                new BigDecimal("0.065"),
                new BigDecimal("1000"),
                new BigDecimal("1000"),
                new BigDecimal("600"),
                new BigDecimal("-0.3"),
                new BigDecimal("10.0")
        );
        BigDecimal p = BigDecimal.valueOf(price);
        DemandMetrics dm = ELASTICITY_ENGINE.evaluateAtPrice(DemandModel.LOGIT, params, p);
        assertTrue(dm.pointElasticity().compareTo(BigDecimal.ZERO) < 0);

        BigDecimal eps = new BigDecimal("0.001");
        DemandMetrics pUp = ELASTICITY_ENGINE.evaluateAtPrice(DemandModel.LOGIT, params, p.add(eps));
        DemandMetrics pDn = ELASTICITY_ENGINE.evaluateAtPrice(DemandModel.LOGIT, params, p.subtract(eps));
        assertTrue(pDn.quantity().compareTo(pUp.quantity()) > 0);

        BigDecimal fdRevDeriv = pUp.revenue().subtract(pDn.revenue())
                .divide(eps.multiply(BigDecimal.valueOf(2L)), MathContext.DECIMAL128);
        assertEquals(fdRevDeriv.doubleValue(), dm.revenuePriceSensitivity().doubleValue(), 1e-4);
    }

    @Provide
    Arbitrary<Double> randomPrices() {
        return Arbitraries.doubles().between(500.0, 1500.0);
    }
}
