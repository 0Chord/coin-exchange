package com.exchange.core.fee

import com.exchange.core.common.Amount
import java.math.BigInteger

class TradingFeeCalculator {
    /** 전달한 대금 전체에 요율을 한 번 적용해 최소 금액 단위 미만을 버린 청구액을 반환한다. */
    fun calculateFee(
        feeBaseAmount: Amount,
        feeRate: FeeRate,
    ): Amount =
        calculateFee(
            feeBaseAmount = feeBaseAmount,
            feeRate = feeRate,
            previousRemainder = FeeRemainder.ZERO,
        ).actualFeeAmount

    /**
     * 이번 체결의 정수 청구액과 같은 주문의 다음 체결로 넘길 나머지를 반환한다.
     * [previousRemainder]에는 이전 체결의 요율이 이미 반영돼 있다. 첫 체결에는 [FeeRemainder.ZERO]를 전달한다.
     */
    fun calculateFee(
        feeBaseAmount: Amount,
        feeRate: FeeRate,
        previousRemainder: FeeRemainder,
    ): TradingFeeCalculation {
        val numerator =
            try {
                val currentFeeNumerator = Math.multiplyExact(feeBaseAmount.value, feeRate.partsPerMillion)
                Math.addExact(currentFeeNumerator, previousRemainder.numerator)
            } catch (_: ArithmeticException) {
                return calculateWithBigInteger(feeBaseAmount, feeRate, previousRemainder)
            }

        return TradingFeeCalculation(
            actualFeeAmount = Amount(numerator / FeeRate.DENOMINATOR),
            remainder = FeeRemainder(numerator % FeeRate.DENOMINATOR),
        )
    }

    private fun calculateWithBigInteger(
        feeBaseAmount: Amount,
        feeRate: FeeRate,
        previousRemainder: FeeRemainder,
    ): TradingFeeCalculation {
        val currentFeeNumerator =
            BigInteger
                .valueOf(feeBaseAmount.value)
                .multiply(BigInteger.valueOf(feeRate.partsPerMillion))

        val totalFeeNumerator =
            currentFeeNumerator.add(
                BigInteger.valueOf(previousRemainder.numerator),
            )

        val quotientAndRemainder =
            totalFeeNumerator.divideAndRemainder(
                BigInteger.valueOf(FeeRate.DENOMINATOR),
            )

        return TradingFeeCalculation(
            actualFeeAmount =
                Amount(
                    quotientAndRemainder[0].longValueExact(),
                ),
            remainder =
                FeeRemainder(
                    quotientAndRemainder[1].longValueExact(),
                ),
        )
    }
}
