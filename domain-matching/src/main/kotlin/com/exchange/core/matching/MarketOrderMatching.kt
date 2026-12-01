package com.exchange.core.matching

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.calculateMarketOrderFee
import com.exchange.core.order.calculateQuoteAmount
import java.math.BigInteger

/** 정책 값은 접수 시 고정한 마켓·수수료 설정에서 전달한다. */
internal fun validateMarketCommand(command: SubmitOrderCommand) {
    require(command.timeInForce == TimeInForce.IOC) { "MARKET requires IOC" }
    require(command.price == null) { "MARKET cannot carry a limit price" }
    val market = requireNotNull(command.marketDefinition) { "MARKET requires a market definition" }
    require(market.marketId == command.marketId) { "market definition does not match the command" }
    require(market.marketOrderProtectionBps != null) { "market orders are not enabled" }
    val feeRate = requireNotNull(command.takerFeePartsPerMillion) { "MARKET requires a taker fee rate" }
    calculateMarketOrderFee(Amount.ZERO, feeRate)
    when (command.side) {
        Side.BUY -> {
            require(command.quantity == null && command.quoteBudget != null && command.quoteBudget.value > 0) {
                "MARKET BUY requires only a positive quote budget"
            }
        }

        Side.SELL -> {
            require(command.quoteBudget == null && command.quantity != null && command.quantity.value > 0) {
                "MARKET SELL requires only a positive quantity"
            }
            market.requireQuantityUnits(command.quantity)
        }
    }
}

/** tick으로 반올림한 경계를 만들지 않고 정확한 유리수 경계 안인지 비교한다. */
internal fun marketPriceProtected(
    command: SubmitOrderCommand,
    referencePrice: Price,
    makerPrice: Price,
): Boolean {
    val basisPoints = requireNotNull(command.marketDefinition?.marketOrderProtectionBps)
    val denominator = BigInteger.valueOf(10_000L)
    val maker = BigInteger.valueOf(makerPrice.value).multiply(denominator)
    val factor = if (command.side == Side.BUY) 10_000L + basisPoints else 10_000L - basisPoints
    val boundary = BigInteger.valueOf(referencePrice.value).multiply(BigInteger.valueOf(factor))
    return if (command.side == Side.BUY) maker <= boundary else maker >= boundary
}

/** 수량 step의 개수를 이진 탐색한다. 예산의 최소 단위 개수만큼 반복하지 않는다. */
internal fun affordableMarketQuantity(
    command: SubmitOrderCommand,
    makerPrice: Price,
    makerQuantity: Quantity,
    previousQuote: Long,
): Quantity {
    val market = requireNotNull(command.marketDefinition)
    val budget = requireNotNull(command.quoteBudget).value
    val feeRate = requireNotNull(command.takerFeePartsPerMillion)
    var lowerSteps = 0L
    var upperSteps = makerQuantity.value / market.quantityStep
    while (lowerSteps < upperSteps) {
        val distance = upperSteps - lowerSteps
        val candidateSteps = lowerSteps + distance / 2 + distance % 2
        val quantity = Quantity(candidateSteps * market.quantityStep)
        val candidateQuote =
            try {
                calculateQuoteAmount(makerPrice, quantity, market.baseAssetScale).value
            } catch (_: IllegalArgumentException) {
                // 마켓 tick/step은 검증됐다. Long 대금 범위를 넘는 후보는 예산에 들어갈 수 없다.
                upperSteps = candidateSteps - 1
                continue
            }
        if (candidateQuote > budget - previousQuote) {
            upperSteps = candidateSteps - 1
            continue
        }
        val totalQuote = previousQuote + candidateQuote
        val totalFee = calculateMarketOrderFee(Amount(totalQuote), feeRate).value
        if (totalFee <= budget - totalQuote) {
            lowerSteps = candidateSteps
        } else {
            upperSteps = candidateSteps - 1
        }
    }
    return Quantity(lowerSteps * market.quantityStep)
}
