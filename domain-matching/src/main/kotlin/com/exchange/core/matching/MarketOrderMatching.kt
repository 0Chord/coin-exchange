package com.exchange.core.matching

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.calculateMarketOrderFee
import com.exchange.core.order.calculateQuoteAmount
import java.math.BigInteger

private const val BASIS_POINT_DENOMINATOR = 10_000L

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
    if (makerPrice == referencePrice) return true
    val factor = if (command.side == Side.BUY) BASIS_POINT_DENOMINATOR + basisPoints else BASIS_POINT_DENOMINATOR - basisPoints
    if (makerPrice.value <= Long.MAX_VALUE / BASIS_POINT_DENOMINATOR && referencePrice.value <= Long.MAX_VALUE / factor) {
        val maker = makerPrice.value * BASIS_POINT_DENOMINATOR
        val boundary = referencePrice.value * factor
        return if (command.side == Side.BUY) maker <= boundary else maker >= boundary
    }
    val maker = BigInteger.valueOf(makerPrice.value).multiply(BigInteger.valueOf(BASIS_POINT_DENOMINATOR))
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
    val quotePerStep =
        try {
            calculateQuoteAmount(makerPrice, Quantity(market.quantityStep), market.baseAssetScale).value
        } catch (_: IllegalArgumentException) {
            // 한 step부터 Long 대금을 넘으면 현재 예산으로는 어떤 양수 수량도 살 수 없다.
            return Quantity.ZERO
        }
    var lowerSteps = 0L
    // 수수료를 제외해도 살 수 없는 범위는 탐색하지 않는다. 실제 선택은 아래 누적 수수료로 판단한다.
    var upperSteps = minOf(makerQuantity.value / market.quantityStep, (budget - previousQuote) / quotePerStep)
    while (lowerSteps < upperSteps) {
        val distance = upperSteps - lowerSteps
        val candidateSteps = lowerSteps + distance / 2 + distance % 2
        // tick/step은 quote 단위로 정확히 나뉜다. 위 상한 때문에 이 곱도 남은 예산 이하로 안전하다.
        val candidateQuote = candidateSteps * quotePerStep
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
