package com.exchange.core.market

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import java.math.BigInteger

@JvmInline
internal value class BaseAssetScale private constructor(
    val unitsPerBaseAsset: Long,
) {
    fun canRepresentQuote(
        priceTick: Long,
        quantityStep: Long,
    ): Boolean {
        if (quantityStep <= Long.MAX_VALUE / priceTick) return priceTick * quantityStep % unitsPerBaseAsset == 0L
        val numerator = BigInteger.valueOf(priceTick).multiply(BigInteger.valueOf(quantityStep))
        return numerator.mod(BigInteger.valueOf(unitsPerBaseAsset)) == BigInteger.ZERO
    }

    fun quoteInRange(
        price: Price,
        quantity: Quantity,
        range: LongRange,
    ): Boolean {
        if (price.value % unitsPerBaseAsset == 0L) {
            val pricePerUnit = price.value / unitsPerBaseAsset
            return quantity.value <= range.last / pricePerUnit && pricePerUnit * quantity.value >= range.first
        }
        if (quantity.value <= Long.MAX_VALUE / price.value) return quoteAmount(price, quantity).value in range

        val quote = exactQuoteAsBigInteger(price, quantity)
        return quote >= BigInteger.valueOf(range.first) && quote <= BigInteger.valueOf(range.last)
    }

    fun quoteAmount(
        price: Price,
        quantity: Quantity,
    ): Amount {
        val maxQuantityForMultiplication = Long.MAX_VALUE / price.value
        if (quantity.value <= maxQuantityForMultiplication) {
            val numerator = price.value * quantity.value
            return Amount(divideExactlyByBaseUnit(numerator))
        }

        if (price.value % unitsPerBaseAsset == 0L) {
            val pricePerUnit = price.value / unitsPerBaseAsset
            if (quantity.value <= Long.MAX_VALUE / pricePerUnit) return Amount(pricePerUnit * quantity.value)
        }
        return quoteAmountBySplittingQuantity(price, quantity, maxQuantityForMultiplication)
    }

    /** 전체 곱이 Long 범위를 넘으면 수량의 정수부와 소수부 대금을 각각 계산한다. */
    private fun quoteAmountBySplittingQuantity(
        price: Price,
        quantity: Quantity,
        maxQuantityForMultiplication: Long,
    ): Amount {
        val wholeQuantity = quantity.value / unitsPerBaseAsset
        val fractionalQuantity = quantity.value % unitsPerBaseAsset
        if (wholeQuantity > maxQuantityForMultiplication || fractionalQuantity > maxQuantityForMultiplication) {
            return quoteAmountWithBigInteger(price, quantity)
        }

        val fractionalQuote = divideExactlyByBaseUnit(price.value * fractionalQuantity)
        val wholeQuote = price.value * wholeQuantity
        if (wholeQuote > Long.MAX_VALUE - fractionalQuote) {
            return quoteAmountWithBigInteger(price, quantity)
        }
        return Amount(wholeQuote + fractionalQuote)
    }

    private fun divideExactlyByBaseUnit(numerator: Long): Long {
        require(numerator % unitsPerBaseAsset == 0L) {
            "reservation amount must align with base asset scale"
        }
        return numerator / unitsPerBaseAsset
    }

    private fun quoteAmountWithBigInteger(
        price: Price,
        quantity: Quantity,
    ): Amount =
        try {
            Amount(exactQuoteAsBigInteger(price, quantity).longValueExact())
        } catch (error: ArithmeticException) {
            throw IllegalArgumentException("reservation amount overflow", error)
        }

    private fun exactQuoteAsBigInteger(
        price: Price,
        quantity: Quantity,
    ): BigInteger {
        val numerator = BigInteger.valueOf(price.value).multiply(BigInteger.valueOf(quantity.value))
        val (quotient, remainder) = numerator.divideAndRemainder(BigInteger.valueOf(unitsPerBaseAsset))
        require(remainder == BigInteger.ZERO) {
            "reservation amount must align with base asset scale"
        }
        return quotient
    }

    companion object {
        private val unitsByDecimalPlaces =
            LongArray(19).apply {
                this[0] = 1L
                for (scale in 1 until size) this[scale] = this[scale - 1] * 10L
            }

        fun fromDecimalPlaces(decimalPlaces: Int): BaseAssetScale {
            require(decimalPlaces in unitsByDecimalPlaces.indices) { "baseAssetScale must be between 0 and 18" }
            return BaseAssetScale(unitsByDecimalPlaces[decimalPlaces])
        }
    }
}
