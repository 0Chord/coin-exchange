package com.exchange.core.matching.command

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.calculateMarketOrderFee
import java.math.BigInteger

/** 시장가 매수와 매도가 공유하는 가격 보호와 누적 수수료 규칙. */
internal sealed class ValidatedMarketOrder(
    val market: MarketDefinition,
    val side: Side,
    protectionBasisPoints: Int,
    private val takerFeePartsPerMillion: Long,
) {
    private val protectionFactor =
        if (side == Side.BUY) BASIS_POINT_DENOMINATOR + protectionBasisPoints else BASIS_POINT_DENOMINATOR - protectionBasisPoints

    /** tick으로 반올림한 경계를 만들지 않고 정확한 유리수 경계 안인지 비교한다. */
    fun isPriceProtected(
        referencePrice: Price,
        makerPrice: Price,
    ): Boolean {
        if (makerPrice == referencePrice) return true
        if (makerPrice.value <= Long.MAX_VALUE / BASIS_POINT_DENOMINATOR && referencePrice.value <= Long.MAX_VALUE / protectionFactor) {
            val maker = makerPrice.value * BASIS_POINT_DENOMINATOR
            val boundary = referencePrice.value * protectionFactor
            return if (side == Side.BUY) maker <= boundary else maker >= boundary
        }
        val maker = BigInteger.valueOf(makerPrice.value).multiply(BigInteger.valueOf(BASIS_POINT_DENOMINATOR))
        val boundary = BigInteger.valueOf(referencePrice.value).multiply(BigInteger.valueOf(protectionFactor))
        return if (side == Side.BUY) maker <= boundary else maker >= boundary
    }

    fun cumulativeFee(executedQuote: Long): Long = calculateMarketOrderFee(Amount(executedQuote), takerFeePartsPerMillion).value

    companion object {
        private const val BASIS_POINT_DENOMINATOR = 10_000L

        fun from(command: SubmitOrderCommand): ValidatedMarketOrder {
            require(command.timeInForce == TimeInForce.IOC) { "MARKET requires IOC" }
            require(command.price == null) { "MARKET cannot carry a limit price" }
            val market = requireNotNull(command.marketDefinition) { "MARKET requires a market definition" }
            require(market.marketId == command.marketId) { "market definition does not match the command" }
            val basisPoints = requireNotNull(market.marketOrderProtectionBps) { "market orders are not enabled" }
            val feeRate = requireNotNull(command.takerFeePartsPerMillion) { "MARKET requires a taker fee rate" }
            calculateMarketOrderFee(Amount.ZERO, feeRate)
            val quantity = command.quantity
            val budget = command.quoteBudget
            return when (command.side) {
                Side.BUY -> {
                    require(quantity == null && budget != null && budget.value > 0) {
                        "MARKET BUY requires only a positive quote budget"
                    }
                    market.requireInitialBudget(budget)
                    ValidatedMarketBuyOrder(market, budget, basisPoints, feeRate)
                }

                Side.SELL -> {
                    require(budget == null && quantity != null && quantity.value > 0) {
                        "MARKET SELL requires only a positive quantity"
                    }
                    market.requireQuantityUnits(quantity)
                    ValidatedMarketSellOrder(market, quantity, basisPoints, feeRate)
                }
            }
        }
    }
}
