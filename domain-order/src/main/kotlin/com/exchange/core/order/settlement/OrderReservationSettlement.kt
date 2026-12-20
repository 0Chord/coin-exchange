package com.exchange.core.order.settlement

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.fee.TradingFeeCalculator
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.Side
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.ReservedLimitBuy
import com.exchange.core.order.reservation.ReservedLimitSell
import com.exchange.core.order.reservation.ReservedMarketBuy
import com.exchange.core.order.reservation.ReservedMarketSell

internal fun OrderReservation.settleFill(
    market: MarketDefinition,
    executionPrice: Price,
    filledQuantity: Quantity,
    liquidityRole: LiquidityRole,
    tradingFeeCalculator: TradingFeeCalculator,
    tradingFeeReserveCalculator: TradingFeeReserveCalculator,
): OrderFillSettlementPlan {
    require(market.marketId == marketId) { "reservation market must match settlement market" }
    check(status == OrderReservationStatus.ACTIVE) { "only active reservation can be filled" }

    order.validateMarketUnits(market)
    if (liquidityRole == LiquidityRole.MAKER) {
        market.requireOrderUnits(executionPrice, filledQuantity)
    } else {
        market.requireExecutionUnits(executionPrice, filledQuantity)
    }
    require(filledQuantity.value > 0) { "filled quantity must be positive" }
    order.validateExecution(executionPrice, liquidityRole)
    require(assetId == side.reservationAsset(market)) {
        when (side) {
            Side.BUY -> "BUY reservation asset must be market quote asset"
            Side.SELL -> "SELL reservation asset must be market base asset"
        }
    }

    return when (val reservedOrder = order) {
        is ReservedLimitBuy -> {
            calculateLimitBuy(
                market = market,
                limitPrice = reservedOrder.limitPrice,
                executionPrice = executionPrice,
                filledQuantity = filledQuantity,
                nextRemainingQuantity = reservedOrder.remainingQuantity.afterFill(filledQuantity),
                liquidityRole = liquidityRole,
                tradingFeeCalculator = tradingFeeCalculator,
                tradingFeeReserveCalculator = tradingFeeReserveCalculator,
            )
        }

        is ReservedLimitSell -> {
            calculateSell(market, executionPrice, filledQuantity, reservedOrder.remainingQuantity, liquidityRole, tradingFeeCalculator)
        }

        is ReservedMarketSell -> {
            calculateSell(market, executionPrice, filledQuantity, reservedOrder.remainingQuantity, liquidityRole, tradingFeeCalculator)
        }

        is ReservedMarketBuy -> {
            calculateMarketBuy(market, executionPrice, filledQuantity, tradingFeeCalculator)
        }
    }
}

private fun Quantity.afterFill(filledQuantity: Quantity): Quantity {
    require(filledQuantity <= this) { "filled quantity must not exceed remaining quantity" }
    return this - filledQuantity
}

private fun OrderReservation.calculateLimitBuy(
    market: MarketDefinition,
    limitPrice: Price,
    executionPrice: Price,
    filledQuantity: Quantity,
    nextRemainingQuantity: Quantity,
    liquidityRole: LiquidityRole,
    tradingFeeCalculator: TradingFeeCalculator,
    tradingFeeReserveCalculator: TradingFeeReserveCalculator,
): OrderFillSettlementPlan {
    val tradeReserveAmountToReduce = market.quoteAmount(limitPrice, filledQuantity)
    val executionTradeAmount =
        if (executionPrice == limitPrice) {
            tradeReserveAmountToReduce
        } else {
            market.quoteAmount(executionPrice, filledQuantity)
        }

    val feeCalculation =
        tradingFeeCalculator.calculateFee(
            feeBaseAmount = executionTradeAmount,
            feeRate = feePolicySnapshot.rateFor(liquidityRole),
            previousRemainder = feeRemainder,
        )
    val actualFeeAmount = feeCalculation.actualFeeAmount

    val nextRemainingTradeReserveAmount = market.quoteAmount(limitPrice, nextRemainingQuantity)

    // 전량 체결하면 소수 나머지가 있어도 다음 체결에 대비해 묶어둘 수수료는 없다.
    val nextRemainingFeeReserveAmount =
        if (nextRemainingQuantity.isZero()) {
            Amount.ZERO
        } else {
            tradingFeeReserveCalculator.calculateReserve(
                feeReserveBaseAmount = nextRemainingTradeReserveAmount,
                maximumFeeRate = feePolicySnapshot.maximumRate(),
                feeRemainder = feeCalculation.remainder,
            )
        }

    require(nextRemainingFeeReserveAmount <= remainingFeeReserveAmount) {
        "required fee reserve must not exceed remaining fee reserve"
    }

    val feeReserveAmountToReduce = Amount(remainingFeeReserveAmount.value - nextRemainingFeeReserveAmount.value)
    require(actualFeeAmount <= feeReserveAmountToReduce) {
        "actual trading fee must not exceed reserved fee amount"
    }

    val totalReservedAmountToReduce = Amount(Math.addExact(tradeReserveAmountToReduce.value, feeReserveAmountToReduce.value))
    val updatedReservation =
        applySettlement(
            nextRemainingQuantity = nextRemainingQuantity,
            reservedAmountToReduce = totalReservedAmountToReduce,
            feeReserveAmountToReduce = feeReserveAmountToReduce,
            nextFeeRemainder = feeCalculation.remainder,
        )
    val totalHoldAmountToConsume = Amount(Math.addExact(executionTradeAmount.value, actualFeeAmount.value))

    // 가격 개선분과 실제로 쓰지 않은 수수료 예약액을 available로 반환한다.
    val holdAmountToRelease = Amount(totalReservedAmountToReduce.value - totalHoldAmountToConsume.value)

    return OrderFillSettlementPlan(
        updatedReservation = updatedReservation,
        reservedAmountToReduce = totalReservedAmountToReduce,
        holdAmountToConsume = totalHoldAmountToConsume,
        holdAmountToRelease = holdAmountToRelease,
        creditAssetId = side.settlementCreditAsset(market),
        creditAmount = Amount(filledQuantity.value),
        feeAssetId = market.quoteAssetId,
        actualFeeAmount = actualFeeAmount,
    )
}

private fun OrderReservation.calculateSell(
    market: MarketDefinition,
    executionPrice: Price,
    filledQuantity: Quantity,
    currentRemainingQuantity: Quantity,
    liquidityRole: LiquidityRole,
    tradingFeeCalculator: TradingFeeCalculator,
): OrderFillSettlementPlan {
    val nextRemainingQuantity = currentRemainingQuantity.afterFill(filledQuantity)
    val reservedAmountToReduce = Amount(filledQuantity.value)
    val grossCreditAmount = market.quoteAmount(executionPrice, filledQuantity)
    val feeCalculation =
        tradingFeeCalculator.calculateFee(
            feeBaseAmount = grossCreditAmount,
            feeRate = feePolicySnapshot.rateFor(liquidityRole),
            previousRemainder = feeRemainder,
        )
    val actualFeeAmount = feeCalculation.actualFeeAmount
    require(actualFeeAmount <= grossCreditAmount) {
        "actual trading fee must not exceed gross settlement amount"
    }

    val creditAmount = Amount(grossCreditAmount.value - actualFeeAmount.value)
    val updatedReservation =
        applySettlement(
            nextRemainingQuantity = nextRemainingQuantity,
            reservedAmountToReduce = reservedAmountToReduce,
            feeReserveAmountToReduce = Amount.ZERO,
            nextFeeRemainder = feeCalculation.remainder,
        )

    return OrderFillSettlementPlan(
        updatedReservation = updatedReservation,
        reservedAmountToReduce = reservedAmountToReduce,
        holdAmountToConsume = reservedAmountToReduce,
        holdAmountToRelease = Amount.ZERO,
        creditAssetId = side.settlementCreditAsset(market),
        creditAmount = creditAmount,
        feeAssetId = market.quoteAssetId,
        actualFeeAmount = actualFeeAmount,
    )
}

private fun OrderReservation.calculateMarketBuy(
    market: MarketDefinition,
    executionPrice: Price,
    filledQuantity: Quantity,
    tradingFeeCalculator: TradingFeeCalculator,
): OrderFillSettlementPlan {
    val executionTradeAmount = market.quoteAmount(executionPrice, filledQuantity)
    val feeCalculation =
        tradingFeeCalculator.calculateFee(
            feeBaseAmount = executionTradeAmount,
            feeRate = feePolicySnapshot.rateFor(LiquidityRole.TAKER),
            previousRemainder = feeRemainder,
        )
    val totalSpend = Amount(Math.addExact(executionTradeAmount.value, feeCalculation.actualFeeAmount.value))
    val updatedReservation =
        applySettlement(
            nextRemainingQuantity = null,
            reservedAmountToReduce = totalSpend,
            feeReserveAmountToReduce = Amount.ZERO,
            nextFeeRemainder = feeCalculation.remainder,
        )

    return OrderFillSettlementPlan(
        updatedReservation = updatedReservation,
        reservedAmountToReduce = totalSpend,
        holdAmountToConsume = totalSpend,
        holdAmountToRelease = Amount.ZERO,
        creditAssetId = side.settlementCreditAsset(market),
        creditAmount = Amount(filledQuantity.value),
        feeAssetId = market.quoteAssetId,
        actualFeeAmount = feeCalculation.actualFeeAmount,
    )
}
