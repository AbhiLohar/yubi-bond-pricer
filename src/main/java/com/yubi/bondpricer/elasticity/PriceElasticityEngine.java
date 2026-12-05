package com.yubi.bondpricer.elasticity;

import com.yubi.bondpricer.engine.ExactBondPricer;
import com.yubi.bondpricer.engine.YtmSolver;
import com.yubi.bondpricer.model.BondTermSheet;
import com.yubi.bondpricer.model.ElasticityResult;
import com.yubi.bondpricer.model.ElasticityResult.DemandCurvePoint;
import com.yubi.bondpricer.model.PricingResult;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Primary-issuance bond price elasticity and optimal clearing engine.
 * Models institutional investor demand Q(P) using either a Constant-Elasticity (isoelastic)
 * or Logit book-building demand curve, computing point price elasticity E_d = (%dQ / %dP),
 * revenue sensitivities dR/dP and dR/dy, and optimal clearing price/yield.
 */
public final class PriceElasticityEngine {

    private static final MathContext OUTPUT_MC = ExactBondPricer.OUTPUT_MC;
    private static final MathContext WORK_MC = new MathContext(56, java.math.RoundingMode.HALF_EVEN);
    private static final BigDecimal BPS_PER_UNIT = BigDecimal.valueOf(10_000L);

    public enum DemandModel {
        CONSTANT_ELASTICITY,
        LOGIT
    }

    /**
     * Calibrated demand curve parameters for primary bond issuance.
     */
    public record DemandParameters(
            BigDecimal benchmarkYield,
            BigDecimal referencePrice,
            BigDecimal referenceOrPoolQuantity,
            BigDecimal targetIssuanceQuantity,
            BigDecimal elasticityOrBeta,
            BigDecimal logitAlpha
    ) {
        public DemandParameters {
            Objects.requireNonNull(benchmarkYield, "benchmarkYield must not be null");
            Objects.requireNonNull(referencePrice, "referencePrice must not be null");
            Objects.requireNonNull(referenceOrPoolQuantity, "referenceOrPoolQuantity must not be null");
            Objects.requireNonNull(targetIssuanceQuantity, "targetIssuanceQuantity must not be null");
            Objects.requireNonNull(elasticityOrBeta, "elasticityOrBeta must not be null");
            Objects.requireNonNull(logitAlpha, "logitAlpha must not be null");

            if (referencePrice.compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("referencePrice must be strictly positive");
            }
            if (referenceOrPoolQuantity.compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("referenceOrPoolQuantity must be strictly positive");
            }
            if (targetIssuanceQuantity.compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("targetIssuanceQuantity must be strictly positive");
            }
            if (elasticityOrBeta.compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("elasticityOrBeta must be strictly positive");
            }
        }

        public static DemandParameters constantElasticity(
                BigDecimal benchmarkYield,
                BigDecimal referencePrice,
                BigDecimal referenceQuantity,
                BigDecimal targetIssuanceQuantity,
                BigDecimal absElasticity
        ) {
            return new DemandParameters(
                    benchmarkYield,
                    referencePrice,
                    referenceQuantity,
                    targetIssuanceQuantity,
                    absElasticity,
                    BigDecimal.ZERO
            );
        }

        public static DemandParameters logit(
                BigDecimal benchmarkYield,
                BigDecimal referencePrice,
                BigDecimal maxPoolQuantity,
                BigDecimal targetIssuanceQuantity,
                BigDecimal logitAlpha,
                BigDecimal logitBeta
        ) {
            if (targetIssuanceQuantity.compareTo(maxPoolQuantity) >= 0) {
                throw new IllegalArgumentException("targetIssuanceQuantity must be strictly less than maxPoolQuantity");
            }
            return new DemandParameters(
                    benchmarkYield,
                    referencePrice,
                    maxPoolQuantity,
                    targetIssuanceQuantity,
                    logitBeta,
                    logitAlpha
            );
        }
    }

    private final ExactBondPricer pricer;

    public PriceElasticityEngine() {
        this(new ExactBondPricer());
    }

    public PriceElasticityEngine(ExactBondPricer pricer) {
        this.pricer = Objects.requireNonNull(pricer, "pricer must not be null");
    }

    public ElasticityResult analyze(
            BondTermSheet bond,
            DemandModel model,
            DemandParameters params,
            BigDecimal evaluatedYield
    ) {
        Objects.requireNonNull(bond, "bond must not be null");
        Objects.requireNonNull(model, "model must not be null");
        Objects.requireNonNull(params, "params must not be null");
        Objects.requireNonNull(evaluatedYield, "evaluatedYield must not be null");

        PricingResult evalPricing = pricer.price(bond, evaluatedYield);
        BigDecimal evaluatedPrice = evalPricing.cleanPrice();
        if (evaluatedPrice.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Evaluated clean price must be positive for elasticity analysis");
        }

        BigDecimal spreadBps = evaluatedYield.subtract(params.benchmarkYield(), WORK_MC).multiply(BPS_PER_UNIT, WORK_MC);
        DemandMetrics evalMetrics = evaluateAtPrice(model, params, evaluatedPrice);

        // dP/dy = -ModifiedDuration * DirtyPrice
        BigDecimal dPdY = evalPricing.modifiedDuration().multiply(evalPricing.dirtyPrice(), WORK_MC).negate();
        BigDecimal revenueYieldSensitivity = evalMetrics.revenuePriceSensitivity().multiply(dPdY, WORK_MC);

        // Compute market-clearing price where Q(P_clear) = targetIssuanceQuantity
        BigDecimal fullSubPrice = solveFullSubscriptionPrice(model, params);
        BigDecimal fullSubYield = YtmSolver.solveExact(bond, fullSubPrice).ytm();

        // Compute optimal clearing price maximizing capped issuance proceeds R(P) = P * min(Q(P), targetIssuance)
        BigDecimal optimalPrice = solveOptimalClearingPrice(bond, model, params, fullSubPrice);
        BigDecimal optimalYield = YtmSolver.solveExact(bond, optimalPrice).ytm();
        BigDecimal optimalSpreadBps = optimalYield.subtract(params.benchmarkYield(), WORK_MC).multiply(BPS_PER_UNIT, WORK_MC);
        DemandMetrics optMetrics = evaluateAtPrice(model, params, optimalPrice);
        BigDecimal effectiveOptimalQty = optMetrics.quantity().min(params.targetIssuanceQuantity());
        BigDecimal optimalRevenue = optimalPrice.multiply(effectiveOptimalQty, WORK_MC);

        // Sample demand curve across yield spread shocks from -100 bps to +100 bps
        int[] shockBps = {-100, -75, -50, -25, 0, 25, 50, 75, 100};
        List<DemandCurvePoint> curve = new ArrayList<>(shockBps.length);
        int m = bond.frequency().compoundingPeriodsPerYear();
        BigDecimal minValidYield = BigDecimal.valueOf(-m).add(new BigDecimal("0.0001"), WORK_MC);

        for (int shock : shockBps) {
            BigDecimal y = evaluatedYield.add(BigDecimal.valueOf(shock).divide(BPS_PER_UNIT, WORK_MC), WORK_MC);
            if (y.compareTo(minValidYield) <= 0) {
                continue;
            }
            BigDecimal p = pricer.cleanPrice(bond, y);
            if (p.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            DemandMetrics dm = evaluateAtPrice(model, params, p);
            BigDecimal sp = y.subtract(params.benchmarkYield(), WORK_MC).multiply(BPS_PER_UNIT, WORK_MC);
            curve.add(new DemandCurvePoint(
                    sp.round(OUTPUT_MC),
                    y.round(OUTPUT_MC),
                    p.round(OUTPUT_MC),
                    dm.quantity().round(OUTPUT_MC),
                    dm.pointElasticity().round(OUTPUT_MC),
                    dm.revenue().round(OUTPUT_MC)
            ));
        }

        return new ElasticityResult(
                bond.bondId(),
                model.name(),
                evaluatedPrice.round(OUTPUT_MC),
                evaluatedYield.round(OUTPUT_MC),
                params.benchmarkYield().round(OUTPUT_MC),
                spreadBps.round(OUTPUT_MC),
                evalMetrics.quantity().round(OUTPUT_MC),
                evalMetrics.pointElasticity().round(OUTPUT_MC),
                evalMetrics.revenue().round(OUTPUT_MC),
                evalMetrics.revenuePriceSensitivity().round(OUTPUT_MC),
                revenueYieldSensitivity.round(OUTPUT_MC),
                optimalPrice.round(OUTPUT_MC),
                optimalYield.round(OUTPUT_MC),
                optimalSpreadBps.round(OUTPUT_MC),
                effectiveOptimalQty.round(OUTPUT_MC),
                optimalRevenue.round(OUTPUT_MC),
                fullSubPrice.round(OUTPUT_MC),
                fullSubYield.round(OUTPUT_MC),
                List.copyOf(curve)
        );
    }

    public DemandMetrics evaluateAtPrice(DemandModel model, DemandParameters params, BigDecimal price) {
        if (price.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("price must be strictly positive");
        }
        BigDecimal p0 = params.referencePrice();
        if (model == DemandModel.CONSTANT_ELASTICITY) {
            BigDecimal eps = params.elasticityOrBeta();
            BigDecimal ratio = price.divide(p0, WORK_MC);
            BigDecimal q = params.referenceOrPoolQuantity()
                    .multiply(ExactBondPricer.pow(ratio, eps.negate()), WORK_MC);
            BigDecimal ed = eps.negate();
            BigDecimal rev = price.multiply(q, WORK_MC);
            BigDecimal dRdP = q.multiply(BigDecimal.ONE.add(ed, WORK_MC), WORK_MC);
            return new DemandMetrics(q, ed, rev, dRdP);
        } else {
            BigDecimal beta = params.elasticityOrBeta();
            BigDecimal u = params.logitAlpha().add(
                    beta.multiply(price.subtract(p0, WORK_MC).divide(p0, WORK_MC), WORK_MC),
                    WORK_MC
            );
            BigDecimal expU = ExactBondPricer.exp(u);
            BigDecimal share = BigDecimal.ONE.divide(BigDecimal.ONE.add(expU, WORK_MC), WORK_MC);
            BigDecimal q = params.referenceOrPoolQuantity().multiply(share, WORK_MC);
            BigDecimal oneMinusShare = BigDecimal.ONE.subtract(share, WORK_MC);
            BigDecimal ed = beta.multiply(price, WORK_MC).divide(p0, WORK_MC)
                    .multiply(oneMinusShare, WORK_MC).negate();
            BigDecimal rev = price.multiply(q, WORK_MC);
            BigDecimal dRdP = q.multiply(BigDecimal.ONE.add(ed, WORK_MC), WORK_MC);
            return new DemandMetrics(q, ed, rev, dRdP);
        }
    }

    public record DemandMetrics(
            BigDecimal quantity,
            BigDecimal pointElasticity,
            BigDecimal revenue,
            BigDecimal revenuePriceSensitivity
    ) {
    }

    private BigDecimal solveFullSubscriptionPrice(DemandModel model, DemandParameters params) {
        BigDecimal p0 = params.referencePrice();
        BigDecimal qTarget = params.targetIssuanceQuantity();
        if (model == DemandModel.CONSTANT_ELASTICITY) {
            BigDecimal ratio = qTarget.divide(params.referenceOrPoolQuantity(), WORK_MC);
            BigDecimal invNegEps = BigDecimal.ONE.divide(params.elasticityOrBeta().negate(), WORK_MC);
            return p0.multiply(ExactBondPricer.pow(ratio, invNegEps), WORK_MC);
        } else {
            BigDecimal odds = params.referenceOrPoolQuantity().divide(qTarget, WORK_MC).subtract(BigDecimal.ONE, WORK_MC);
            BigDecimal lnOdds = ExactBondPricer.ln(odds);
            BigDecimal relShift = lnOdds.subtract(params.logitAlpha(), WORK_MC)
                    .divide(params.elasticityOrBeta(), WORK_MC);
            return p0.multiply(BigDecimal.ONE.add(relShift, WORK_MC), WORK_MC);
        }
    }

    private BigDecimal solveOptimalClearingPrice(
            BondTermSheet bond,
            DemandModel model,
            DemandParameters params,
            BigDecimal fullSubPrice
    ) {
        // Keep price strictly below maximum undiscounted cash payout so YTM > -m exists
        BigDecimal maxCash = pricer.price(bond, BigDecimal.ZERO).totalUndiscountedCashFlows();
        BigDecimal maxSolvablePrice = maxCash.multiply(new BigDecimal("1.5"), WORK_MC);

        if (model == DemandModel.CONSTANT_ELASTICITY) {
            // For |Ed| > 1, P*Q(P) declines above P_clear, so full-subscription clearing price P_clear is optimal.
            // For |Ed| <= 1, revenue rises with P; cap at 1.25 * referencePrice or fullSubPrice.
            if (params.elasticityOrBeta().compareTo(BigDecimal.ONE) >= 0) {
                return fullSubPrice.min(maxSolvablePrice);
            }
            BigDecimal ceiling = params.referencePrice().multiply(new BigDecimal("1.25"), WORK_MC).min(maxSolvablePrice);
            return ceiling.max(fullSubPrice);
        }

        // For LOGIT, unconstrained revenue P*Q(P) peaks uniquely where pointElasticity(P) == -1.
        // Since E_d(P) is strictly decreasing from 0 to -inf, locate root via bisection.
        BigDecimal low = params.referencePrice().multiply(new BigDecimal("0.05"), WORK_MC);
        BigDecimal high = maxSolvablePrice;
        while (evaluateAtPrice(model, params, high).pointElasticity().compareTo(BigDecimal.ONE.negate()) > 0
                && high.compareTo(maxSolvablePrice.multiply(BigDecimal.TEN, WORK_MC)) < 0) {
            high = high.multiply(BigDecimal.valueOf(2L), WORK_MC);
        }

        BigDecimal half = new BigDecimal("0.5");
        for (int i = 0; i < 120; i++) {
            BigDecimal mid = low.add(high, WORK_MC).multiply(half, WORK_MC);
            BigDecimal ed = evaluateAtPrice(model, params, mid).pointElasticity();
            if (ed.compareTo(BigDecimal.ONE.negate()) > 0) {
                low = mid;
            } else {
                high = mid;
            }
            if (high.subtract(low, WORK_MC).abs().compareTo(new BigDecimal("1e-20")) <= 0) {
                break;
            }
        }
        BigDecimal unconstrainedOpt = low.add(high, WORK_MC).multiply(half, WORK_MC);

        // Compare capped proceeds R_capped(P) = P * min(Q(P), targetIssuance) at P_clear vs unconstrainedOpt
        BigDecimal cappedAtFullSub = fullSubPrice.multiply(params.targetIssuanceQuantity(), WORK_MC);
        DemandMetrics optDm = evaluateAtPrice(model, params, unconstrainedOpt);
        BigDecimal cappedAtUnconstrained = unconstrainedOpt.multiply(
                optDm.quantity().min(params.targetIssuanceQuantity()), WORK_MC
        );
        return cappedAtFullSub.compareTo(cappedAtUnconstrained) >= 0
                ? fullSubPrice.min(maxSolvablePrice)
                : unconstrainedOpt.min(maxSolvablePrice);
    }
}
