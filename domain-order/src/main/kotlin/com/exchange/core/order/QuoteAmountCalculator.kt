package com.exchange.core.order

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import java.math.BigInteger

private val quoteBaseUnits =
    LongArray(19).apply {
        this[0] = 1L
        for (scale in 1 until size) this[scale] = this[scale - 1] * 10L
    }

/**
 * base 최소 단위로 표현한 [quantity]에 대해 `price × quantity ÷ 10^baseAssetScale`로 quote 대금을 구한다.
 * @throws IllegalArgumentException quote 최소 단위 미만의 나머지가 있거나 대금이 Long 범위를 넘을 때
 */
fun calculateQuoteAmount(
    price: Price,
    quantity: Quantity,
    baseAssetScale: Int,
): Amount {
    if (baseAssetScale !in quoteBaseUnits.indices) {
        return calculateQuoteAmountWithBigInteger(price, quantity, baseAssetScale)
    }
    val baseUnit = quoteBaseUnits[baseAssetScale]
    val maxQuantity = Long.MAX_VALUE / price.value
    if (quantity.value > maxQuantity) {
        // 전체 곱은 넘쳐도 단위를 환산한 대금은 Long에 들어갈 수 있다.
        val wholeQuantity = quantity.value / baseUnit
        val fractionalQuantity = quantity.value % baseUnit
        if (wholeQuantity > maxQuantity || fractionalQuantity > maxQuantity) {
            return calculateQuoteAmountWithBigInteger(price, quantity, baseAssetScale)
        }
        val fractionalNumerator = price.value * fractionalQuantity
        require(fractionalNumerator % baseUnit == 0L) {
            "reservation amount must align with base asset scale"
        }
        val wholeQuote = price.value * wholeQuantity
        val fractionalQuote = fractionalNumerator / baseUnit
        if (wholeQuote > Long.MAX_VALUE - fractionalQuote) {
            return calculateQuoteAmountWithBigInteger(price, quantity, baseAssetScale)
        }
        return Amount(wholeQuote + fractionalQuote)
    }
    val numerator = price.value * quantity.value
    require(numerator % baseUnit == 0L) {
        "reservation amount must align with base asset scale"
    }
    return Amount(numerator / baseUnit)
}

private fun calculateQuoteAmountWithBigInteger(
    price: Price,
    quantity: Quantity,
    baseAssetScale: Int,
): Amount {
    val numerator =
        BigInteger
            .valueOf(price.value)
            .multiply(BigInteger.valueOf(quantity.value))

    val baseUnit = BigInteger.TEN.pow(baseAssetScale)
    val quotientAndRemainder =
        numerator.divideAndRemainder(baseUnit)

    val quotient = quotientAndRemainder[0]
    val remainder = quotientAndRemainder[1]

    require(remainder == BigInteger.ZERO) {
        "reservation amount must align with base asset scale"
    }

    val amountValue =
        try {
            quotient.longValueExact()
        } catch (error: ArithmeticException) {
            throw IllegalArgumentException(
                "reservation amount overflow",
                error,
            )
        }

    return Amount(amountValue)
}
