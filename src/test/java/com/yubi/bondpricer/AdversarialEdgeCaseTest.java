package com.yubi.bondpricer;

import com.yubi.bondpricer.elasticity.PriceElasticityEngine;
import com.yubi.bondpricer.elasticity.PriceElasticityEngine.DemandModel;
import com.yubi.bondpricer.elasticity.PriceElasticityEngine.DemandParameters;
import com.yubi.bondpricer.engine.ExactBondPricer;
import com.yubi.bondpricer.engine.FastBatchPricer;
import com.yubi.bondpricer.engine.YtmSolver;
import com.yubi.bondpricer.model.BondTermSheet;
import com.yubi.bondpricer.model.DayCountConvention;
import com.yubi.bondpricer.model.ElasticityResult;
import com.yubi.bondpricer.model.Frequency;
import com.yubi.bondpricer.model.PricingResult;
import com.yubi.bondpricer.schedule.CashFlowScheduleGenerator;
import com.yubi.bondpricer.schedule.CashFlowScheduleGenerator.CashFlowSchedule;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdversarialEdgeCaseTest {

    private final ExactBondPricer exactPricer = new ExactBondPricer();
    private final FastBatchPricer fastPricer = new FastBatchPricer();

    @Test
    void zeroCouponBondWithNegativeAndDistressedYields() {
        BondTermSheet zero = BondTermSheet.standard(
                "ZERO-10Y",
                new BigDecimal("1000"),
                BigDecimal.ZERO,
                Frequency.ZERO_COUPON,
                DayCountConvention.ACT_ACT_ICMA,
                LocalDate.of(2024, 1, 1),
                LocalDate.of(2025, 1, 1),
                LocalDate.of(2034, 1, 1) // 9 years remaining
        );

        // Negative yield: -2% -> trades strictly above face value
        BigDecimal negYtm = new BigDecimal("-0.02");
        PricingResult negRes = exactPricer.price(zero, negYtm);
        assertTrue(negRes.cleanPrice().doubleValue() > 1000.0);
        assertEquals(0, BigDecimal.ZERO.compareTo(negRes.accruedInterest()));
        BigDecimal solvedNeg = YtmSolver.solveExact(zero, negRes.cleanPrice()).ytm();
        assertEquals(-0.02, solvedNeg.doubleValue(), 1e-12);

        // Distressed yield: +150%
        BigDecimal distressedYtm = new BigDecimal("1.50");
        PricingResult distRes = exactPricer.price(zero, distressedYtm);
        assertTrue(distRes.cleanPrice().doubleValue() > 0.0 && distRes.cleanPrice().doubleValue() < 1.0);
        BigDecimal solvedDist = YtmSolver.solveExact(zero, distRes.cleanPrice()).ytm();
        assertEquals(1.50, solvedDist.doubleValue(), 1e-12);
    }

    @Test
    void negativeYieldMinusTwoPercentAndExtremeDistressedYield150To200PercentCouponBond() {
        BondTermSheet bond = BondTermSheet.standard(
                "STRESS-CORP-10Y",
                new BigDecimal("1000"),
                new BigDecimal("0.06"),
                Frequency.SEMI_ANNUAL,
                DayCountConvention.ACT_ACT_ICMA,
                LocalDate.of(2024, 3, 15),
                LocalDate.of(2026, 3, 15),
                LocalDate.of(2034, 3, 15)
        );

        // -2% yield
        PricingResult neg = exactPricer.price(bond, new BigDecimal("-0.02"));
        assertTrue(neg.cleanPrice().doubleValue() > 1000.0);
        BigDecimal solvedNeg = YtmSolver.solveExact(bond, neg.cleanPrice()).ytm();
        assertEquals(-0.02, solvedNeg.doubleValue(), 1e-12);

        // +150% distressed yield
        PricingResult dist150 = exactPricer.price(bond, new BigDecimal("1.50"));
        BigDecimal solved150 = YtmSolver.solveExact(bond, dist150.cleanPrice()).ytm();
        assertEquals(1.50, solved150.doubleValue(), 1e-12);
        assertEquals(dist150.cleanPrice().doubleValue(), fastPricer.priceClean(bond, 1.50), 1e-8);

        // +200% extreme distressed yield
        PricingResult dist200 = exactPricer.price(bond, new BigDecimal("2.00"));
        BigDecimal solved200 = YtmSolver.solveExact(bond, dist200.cleanPrice()).ytm();
        assertEquals(2.00, solved200.doubleValue(), 1e-12);
        assertEquals(dist200.cleanPrice().doubleValue(), fastPricer.priceClean(bond, 2.00), 1e-8);
    }

    @Test
    void oneDayToMaturityBond() {
        BondTermSheet oneDayBond = BondTermSheet.standard(
                "ONEDAY-T-BILL",
                new BigDecimal("1000"),
                new BigDecimal("0.08"),
                Frequency.SEMI_ANNUAL,
                DayCountConvention.ACT_365_FIXED,
                LocalDate.of(2025, 10, 15),
                LocalDate.of(2026, 4, 14),
                LocalDate.of(2026, 4, 15)
        );

        BigDecimal ytm = new BigDecimal("0.075");
        PricingResult exact = exactPricer.price(oneDayBond, ytm);
        double fast = fastPricer.priceClean(oneDayBond, 0.075);

        assertEquals(1, exact.remainingCashFlows());
        assertEquals(exact.cleanPrice().doubleValue(), fast, 1e-9);
        assertTrue(exact.macaulayDuration().doubleValue() > 0.0 && exact.macaulayDuration().doubleValue() < 0.01);
        assertTrue(exact.convexity().doubleValue() > 0.0);

        BigDecimal roundTripYtm = YtmSolver.solveExact(oneDayBond, exact.cleanPrice()).ytm();
        assertEquals(0.075, roundTripYtm.doubleValue(), 1e-11);
    }

    @Test
    void fiftyYearQuarterlyAndSemiAnnualBond() {
        BondTermSheet bond50y = BondTermSheet.standard(
                "CENTURY-50Y-QUARTERLY",
                new BigDecimal("1000"),
                new BigDecimal("0.055"),
                Frequency.QUARTERLY,
                DayCountConvention.ACT_ACT_ICMA,
                LocalDate.of(2026, 1, 15),
                LocalDate.of(2026, 3, 1), // mid-period settlement
                LocalDate.of(2076, 1, 15)
        );

        PricingResult res = exactPricer.price(bond50y, new BigDecimal("0.0625"));
        assertEquals(200, res.remainingCashFlows());
        double fast = fastPricer.priceClean(bond50y, 0.0625);
        assertEquals(res.cleanPrice().doubleValue(), fast, 1e-7);

        // Also test YTM recovery at distressed 150% and negative -2% on 50-year bond!
        PricingResult dist50 = exactPricer.price(bond50y, new BigDecimal("1.50"));
        assertEquals(1.50, YtmSolver.solveExact(bond50y, dist50.cleanPrice()).ytm().doubleValue(), 1e-11);

        PricingResult neg50 = exactPricer.price(bond50y, new BigDecimal("-0.02"));
        assertEquals(-0.02, YtmSolver.solveExact(bond50y, neg50.cleanPrice()).ytm().doubleValue(), 1e-11);
    }

    @Test
    void leapDayMaturityAndModifiedFollowingAdjustment() {
        // Maturity on Feb 29, 2028 (leap year) with EOM alignment
        BondTermSheet leapBond = BondTermSheet.standard(
                "LEAP-MAT-2028",
                new BigDecimal("1000"),
                new BigDecimal("0.06"),
                Frequency.SEMI_ANNUAL,
                DayCountConvention.ACT_ACT_ICMA,
                LocalDate.of(2024, 2, 29),
                LocalDate.of(2024, 2, 29),
                LocalDate.of(2028, 2, 29)
        );

        CashFlowSchedule schedule = CashFlowScheduleGenerator.generate(leapBond);
        assertEquals(8, schedule.cashFlows().size());
        assertEquals(LocalDate.of(2024, 8, 31), schedule.cashFlows().get(0).accrualEndDate());
        assertEquals(LocalDate.of(2025, 2, 28), schedule.cashFlows().get(1).accrualEndDate());
        assertEquals(LocalDate.of(2028, 2, 29), schedule.cashFlows().get(7).accrualEndDate());

        // Par bond on Feb 29 issue date
        PricingResult par = exactPricer.price(leapBond, new BigDecimal("0.06"));
        assertEquals(1000.0, par.cleanPrice().doubleValue(), 1e-12);

        // Modified Following: Sat Jan 31, 2026 crosses to Feb -> rolls back to Fri Jan 30, 2026
        LocalDate rolledBack = CashFlowScheduleGenerator.adjustModifiedFollowing(
                LocalDate.of(2026, 1, 31), java.util.Set.of());
        assertEquals(LocalDate.of(2026, 1, 30), rolledBack);
        assertEquals(DayOfWeek.FRIDAY, rolledBack.getDayOfWeek());

        // Modified Following: Sat Jan 17, 2026 rolls forward to Mon Jan 19, 2026
        LocalDate rolledFwd = CashFlowScheduleGenerator.adjustModifiedFollowing(
                LocalDate.of(2026, 1, 17), java.util.Set.of());
        assertEquals(LocalDate.of(2026, 1, 19), rolledFwd);
    }

    @Test
    void shortAndLongStubPeriodsWorkAndMatchBetweenEngines() {
        BondTermSheet longFrontStub = BondTermSheet.builder()
                .bondId("LONG-STUB")
                .faceValue(new BigDecimal("1000"))
                .couponRate(new BigDecimal("0.08"))
                .frequency(Frequency.SEMI_ANNUAL)
                .dayCountConvention(DayCountConvention.ACT_ACT_ICMA)
                .issueDate(LocalDate.of(2025, 1, 15))
                .firstCouponDate(LocalDate.of(2025, 10, 15)) // 9-month long front stub
                .penultimateCouponDate(LocalDate.of(2027, 10, 15))
                .settlementDate(LocalDate.of(2025, 4, 1))
                .maturityDate(LocalDate.of(2028, 1, 15)) // 3-month short back stub
                .build();

        CashFlowSchedule schedule = CashFlowScheduleGenerator.generate(longFrontStub);
        assertTrue(schedule.cashFlows().get(0).stub());
        assertFalse(schedule.cashFlows().get(1).stub());
        assertTrue(schedule.cashFlows().get(schedule.cashFlows().size() - 1).stub());

        PricingResult exact = exactPricer.price(longFrontStub, new BigDecimal("0.075"));
        double fast = fastPricer.priceClean(longFrontStub, 0.075);
        assertEquals(exact.cleanPrice().doubleValue(), fast, 1e-8);
        assertEquals(0.075, YtmSolver.solveExact(longFrontStub, exact.cleanPrice()).ytm().doubleValue(), 1e-11);
    }

    @Test
    void primaryIssuanceElasticityFindsOptimalClearingPrice() {
        BondTermSheet bond = BondTermSheet.standard(
                "PRIMARY-ISSUANCE",
                new BigDecimal("1000"),
                new BigDecimal("0.08"),
                Frequency.SEMI_ANNUAL,
                DayCountConvention.ACT_ACT_ICMA,
                LocalDate.of(2026, 1, 15),
                LocalDate.of(2026, 1, 15),
                LocalDate.of(2031, 1, 15)
        );
        PriceElasticityEngine engine = new PriceElasticityEngine(exactPricer);
        DemandParameters logitParams = DemandParameters.logit(
                new BigDecimal("0.065"),
                new BigDecimal("1000"),
                new BigDecimal("1000"),
                new BigDecimal("600"),
                new BigDecimal("-0.4"),
                new BigDecimal("14.0")
        );
        ElasticityResult result = engine.analyze(bond, DemandModel.LOGIT, logitParams, new BigDecimal("0.08"));
        assertTrue(result.pointElasticity().doubleValue() < 0.0);
        assertTrue(result.optimalClearingPrice().doubleValue() > 900.0);
        assertTrue(result.optimalRevenue().doubleValue() >= result.revenue().min(new BigDecimal("600").multiply(result.evaluatedPrice())).doubleValue() - 1e-6);
        assertEquals(9, result.curvePoints().size());
    }

    @Test
    void invalidTermSheetsAndImpossibleYieldsThrowCleanExceptions() {
        assertThrows(IllegalArgumentException.class, () -> BondTermSheet.standard(
                "BAD-ZERO",
                new BigDecimal("1000"),
                new BigDecimal("0.05"),
                Frequency.ZERO_COUPON,
                DayCountConvention.ACT_365_FIXED,
                LocalDate.of(2025, 1, 1),
                LocalDate.of(2025, 1, 1),
                LocalDate.of(2030, 1, 1)
        ));

        BondTermSheet valid = BondTermSheet.standard(
                "VALID",
                new BigDecimal("1000"),
                new BigDecimal("0.05"),
                Frequency.ANNUAL,
                DayCountConvention.ACT_ACT_ICMA,
                LocalDate.of(2025, 1, 1),
                LocalDate.of(2025, 1, 1),
                LocalDate.of(2030, 1, 1)
        );

        assertThrows(IllegalArgumentException.class, () -> exactPricer.price(valid, new BigDecimal("-1.0")));
        assertThrows(IllegalArgumentException.class, () -> YtmSolver.solveFast(valid, -5.0));
    }
}
