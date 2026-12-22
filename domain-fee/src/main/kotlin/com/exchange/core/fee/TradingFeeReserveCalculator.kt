package com.exchange.core.fee

import com.exchange.core.common.Amount
import java.math.BigInteger

class TradingFeeReserveCalculator {
    /** 신규 주문의 대금과 maker·taker 중 높은 요율로 수수료 예약액을 올림 계산한다. */
    fun calculateReserve(
        feeReserveBaseAmount: Amount,
        maximumFeeRate: FeeRate,
    ): Amount =
        calculateReserve(
            feeReserveBaseAmount = feeReserveBaseAmount,
            maximumFeeRate = maximumFeeRate,
            feeRemainder = FeeRemainder.ZERO,
        )

    /**
     * 남은 지정가 대금의 최대 수수료에 이월분을 더해 최소 금액 단위로 올림한다.
     * 전량 체결 시 예약액은 호출부가 0으로 정리한다.
     */
    fun calculateReserve(
        feeReserveBaseAmount: Amount,
        maximumFeeRate: FeeRate,
        feeRemainder: FeeRemainder,
    ): Amount {
        val numerator =
            try {
                Math.addExact(
                    Math.multiplyExact(feeReserveBaseAmount.value, maximumFeeRate.partsPerMillion),
                    feeRemainder.numerator,
                )
            } catch (_: ArithmeticException) {
                return calculateWithBigInteger(feeReserveBaseAmount, maximumFeeRate, feeRemainder)
            }

        val quotient = numerator / FeeRate.DENOMINATOR
        return Amount(
            if (numerator % FeeRate.DENOMINATOR == 0L) quotient else quotient + 1,
        )
    }

    private fun calculateWithBigInteger(
        feeReserveBaseAmount: Amount,
        maximumFeeRate: FeeRate,
        feeRemainder: FeeRemainder,
    ): Amount {
        val numerator =
            BigInteger
                .valueOf(feeReserveBaseAmount.value)
                .multiply(
                    BigInteger.valueOf(maximumFeeRate.partsPerMillion),
                ).add(
                    BigInteger.valueOf(feeRemainder.numerator),
                )

        val denominator =
            BigInteger.valueOf(FeeRate.DENOMINATOR)

        val quotientAndRemainder =
            numerator.divideAndRemainder(denominator)

        val roundedUpAmount =
            if (quotientAndRemainder[1] == BigInteger.ZERO) {
                quotientAndRemainder[0]
            } else {
                quotientAndRemainder[0].add(BigInteger.ONE)
            }

        return Amount(roundedUpAmount.longValueExact())
    }
}
