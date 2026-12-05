package com.yubi.bondpricer.model;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Objects;

/**
 * Immutable specification of a fixed-rate or zero-coupon bond term sheet.
 */
public record BondTermSheet(
        String bondId,
        BigDecimal faceValue,
        BigDecimal couponRate,
        Frequency frequency,
        DayCountConvention dayCountConvention,
        LocalDate issueDate,
        LocalDate settlementDate,
        LocalDate maturityDate,
        LocalDate firstCouponDate,
        LocalDate penultimateCouponDate,
        boolean adjustPaymentDates,
        boolean endOfMonthRule
) {
    public BondTermSheet {
        Objects.requireNonNull(bondId, "bondId must not be null");
        Objects.requireNonNull(faceValue, "faceValue must not be null");
        Objects.requireNonNull(couponRate, "couponRate must not be null");
        Objects.requireNonNull(frequency, "frequency must not be null");
        Objects.requireNonNull(dayCountConvention, "dayCountConvention must not be null");
        Objects.requireNonNull(issueDate, "issueDate must not be null");
        Objects.requireNonNull(settlementDate, "settlementDate must not be null");
        Objects.requireNonNull(maturityDate, "maturityDate must not be null");

        if (bondId.isBlank()) {
            throw new IllegalArgumentException("bondId must not be blank");
        }
        if (faceValue.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("faceValue must be strictly positive");
        }
        if (couponRate.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("couponRate must be non-negative");
        }
        if (frequency == Frequency.ZERO_COUPON && couponRate.compareTo(BigDecimal.ZERO) != 0) {
            throw new IllegalArgumentException("Zero-coupon bond must have zero couponRate");
        }
        if (settlementDate.isBefore(issueDate)) {
            throw new IllegalArgumentException("settlementDate must not precede issueDate");
        }
        if (!settlementDate.isBefore(maturityDate)) {
            throw new IllegalArgumentException("settlementDate must be strictly before maturityDate");
        }
        if (firstCouponDate != null) {
            if (!firstCouponDate.isAfter(issueDate) || firstCouponDate.isAfter(maturityDate)) {
                throw new IllegalArgumentException("firstCouponDate must lie in (issueDate, maturityDate]");
            }
        }
        if (penultimateCouponDate != null) {
            if (penultimateCouponDate.isBefore(issueDate) || !penultimateCouponDate.isBefore(maturityDate)) {
                throw new IllegalArgumentException("penultimateCouponDate must lie in [issueDate, maturityDate)");
            }
        }
        if (firstCouponDate != null && penultimateCouponDate != null
                && firstCouponDate.isAfter(penultimateCouponDate)) {
            throw new IllegalArgumentException("firstCouponDate must not be after penultimateCouponDate");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static BondTermSheet standard(
            String bondId,
            BigDecimal faceValue,
            BigDecimal couponRate,
            Frequency frequency,
            DayCountConvention dayCountConvention,
            LocalDate issueDate,
            LocalDate settlementDate,
            LocalDate maturityDate
    ) {
        return builder()
                .bondId(bondId)
                .faceValue(faceValue)
                .couponRate(couponRate)
                .frequency(frequency)
                .dayCountConvention(dayCountConvention)
                .issueDate(issueDate)
                .settlementDate(settlementDate)
                .maturityDate(maturityDate)
                .build();
    }

    public static final class Builder {
        private String bondId = "BOND-001";
        private BigDecimal faceValue = new BigDecimal("1000");
        private BigDecimal couponRate = BigDecimal.ZERO;
        private Frequency frequency = Frequency.SEMI_ANNUAL;
        private DayCountConvention dayCountConvention = DayCountConvention.ACT_ACT_ICMA;
        private LocalDate issueDate;
        private LocalDate settlementDate;
        private LocalDate maturityDate;
        private LocalDate firstCouponDate;
        private LocalDate penultimateCouponDate;
        private boolean adjustPaymentDates = true;
        private boolean endOfMonthRule = true;

        public Builder bondId(String bondId) {
            this.bondId = bondId;
            return this;
        }

        public Builder faceValue(BigDecimal faceValue) {
            this.faceValue = faceValue;
            return this;
        }

        public Builder faceValue(double faceValue) {
            this.faceValue = BigDecimal.valueOf(faceValue);
            return this;
        }

        public Builder couponRate(BigDecimal couponRate) {
            this.couponRate = couponRate;
            return this;
        }

        public Builder couponRate(double couponRate) {
            this.couponRate = BigDecimal.valueOf(couponRate);
            return this;
        }

        public Builder frequency(Frequency frequency) {
            this.frequency = frequency;
            return this;
        }

        public Builder dayCountConvention(DayCountConvention dayCountConvention) {
            this.dayCountConvention = dayCountConvention;
            return this;
        }

        public Builder issueDate(LocalDate issueDate) {
            this.issueDate = issueDate;
            return this;
        }

        public Builder settlementDate(LocalDate settlementDate) {
            this.settlementDate = settlementDate;
            return this;
        }

        public Builder maturityDate(LocalDate maturityDate) {
            this.maturityDate = maturityDate;
            return this;
        }

        public Builder firstCouponDate(LocalDate firstCouponDate) {
            this.firstCouponDate = firstCouponDate;
            return this;
        }

        public Builder penultimateCouponDate(LocalDate penultimateCouponDate) {
            this.penultimateCouponDate = penultimateCouponDate;
            return this;
        }

        public Builder adjustPaymentDates(boolean adjustPaymentDates) {
            this.adjustPaymentDates = adjustPaymentDates;
            return this;
        }

        public Builder endOfMonthRule(boolean endOfMonthRule) {
            this.endOfMonthRule = endOfMonthRule;
            return this;
        }

        public BondTermSheet build() {
            return new BondTermSheet(
                    bondId,
                    faceValue,
                    couponRate,
                    frequency,
                    dayCountConvention,
                    issueDate,
                    settlementDate,
                    maturityDate,
                    firstCouponDate,
                    penultimateCouponDate,
                    adjustPaymentDates,
                    endOfMonthRule
            );
        }
    }
}
