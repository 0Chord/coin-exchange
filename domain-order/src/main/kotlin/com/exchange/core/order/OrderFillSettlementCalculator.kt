package com.exchange.core.order

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.fee.TradingFeeCalculator
import com.exchange.core.fee.TradingFeeReserveCalculator

/**
 * 체결 한 건에 적용할 주문별 예약과 사용자 잔고의 변경량.
 *
 * [reservedAmountToReduce]는 주문 예약 감소액이다.
 * [holdAmountToConsume]과 [holdAmountToRelease]는 사용자 잔고의 예약액에서 소비하거나 반환할 금액이다.
 * [creditAmount]는 매수자가 받을 base 수량 또는 매도자가 받을 수수료 차감 후 quote 대금이다.
 * [actualFeeAmount]는 매수 소비액이나 매도 순지급액에 이미 반영된 quote 수수료로, 원장 기록에 사용한다.
 */
data class OrderFillSettlementPlan(
    val updatedReservation: OrderReservation,
    val reservedAmountToReduce: Amount,
    val holdAmountToConsume: Amount,
    val holdAmountToRelease: Amount,
    val creditAssetId: AssetId,
    val creditAmount: Amount,
    val feeAssetId: AssetId,
    val actualFeeAmount: Amount,
)

/** 체결 한 건의 정산 계획을 계산한다. 잔고 반영과 저장은 호출부가 담당한다. */
class OrderFillSettlementCalculator(
    private val tradingFeeCalculator: TradingFeeCalculator,
    private val tradingFeeReserveCalculator: TradingFeeReserveCalculator,
) {
    /** 활성 예약에 같은 마켓의 체결을 적용할 계획을 만든다. 시장가 주문의 체결 역할은 [LiquidityRole.TAKER]다. */
    fun calculate(
        market: MarketDefinition,
        reservation: OrderReservation,
        executionPrice: Price,
        filledQuantity: Quantity,
        liquidityRole: LiquidityRole,
    ): OrderFillSettlementPlan {
        require(market.marketId == reservation.marketId) {
            "reservation market must match settlement market"
        }
        if (reservation.orderType == OrderType.LIMIT) {
            val limitPrice = requireNotNull(reservation.limitPrice)
            market.requireOrderUnits(limitPrice, requireNotNull(reservation.initialQuantity))
            market.requireOrderUnits(limitPrice, requireNotNull(reservation.remainingQuantity))
        } else {
            require(liquidityRole == LiquidityRole.TAKER) { "market orders cannot be makers" }
            if (reservation.side == Side.SELL) {
                market.requireQuantityUnits(requireNotNull(reservation.initialQuantity))
                market.requireQuantityUnits(requireNotNull(reservation.remainingQuantity))
            }
        }
        market.requireOrderUnits(executionPrice, filledQuantity)
        require(filledQuantity.value > 0) { "filled quantity must be positive" }

        if (reservation.orderType == OrderType.MARKET && reservation.side == Side.BUY) {
            return calculateMarketBuy(market, reservation, executionPrice, filledQuantity)
        }

        return when (reservation.side) {
            Side.BUY -> {
                calculateBuy(
                    market = market,
                    reservation = reservation,
                    executionPrice = executionPrice,
                    filledQuantity = filledQuantity,
                    liquidityRole = liquidityRole,
                )
            }

            Side.SELL -> {
                calculateSell(
                    market = market,
                    reservation = reservation,
                    executionPrice = executionPrice,
                    filledQuantity = filledQuantity,
                    liquidityRole = liquidityRole,
                )
            }
        }
    }

    private fun calculateBuy(
        market: MarketDefinition,
        reservation: OrderReservation,
        executionPrice: Price,
        filledQuantity: Quantity,
        liquidityRole: LiquidityRole,
    ): OrderFillSettlementPlan {
        require(reservation.assetId == market.quoteAssetId) {
            "BUY reservation asset must be market quote asset"
        }

        val limitPrice = requireNotNull(reservation.limitPrice)
        require(executionPrice <= limitPrice) {
            "BUY execution price must not exceed limit price"
        }

        val tradeReserveAmountToReduce =
            calculateQuoteAmount(
                price = limitPrice,
                quantity = filledQuantity,
                baseAssetScale = market.baseAssetScale,
            )

        val executionTradeAmount =
            if (executionPrice == limitPrice) {
                tradeReserveAmountToReduce
            } else {
                calculateQuoteAmount(
                    price = executionPrice,
                    quantity = filledQuantity,
                    baseAssetScale = market.baseAssetScale,
                )
            }

        val feeCalculation =
            tradingFeeCalculator.calculateFee(
                feeBaseAmount = executionTradeAmount,
                feeRate = reservation.feePolicySnapshot.rateFor(liquidityRole),
                previousRemainder = reservation.feeRemainder,
            )

        val actualFeeAmount = feeCalculation.actualFeeAmount

        val nextRemainingQuantity =
            requireNotNull(reservation.remainingQuantity) - filledQuantity

        val nextRemainingTradeReserveAmount =
            calculateQuoteAmount(
                price = limitPrice,
                quantity = nextRemainingQuantity,
                baseAssetScale = market.baseAssetScale,
            )

        // 전량 체결하면 소수 나머지가 있어도 다음 체결에 대비해 묶어둘 수수료는 없다.
        val nextRemainingFeeReserveAmount =
            if (nextRemainingQuantity.isZero()) {
                Amount.ZERO
            } else {
                tradingFeeReserveCalculator.calculateReserve(
                    feeReserveBaseAmount = nextRemainingTradeReserveAmount,
                    maximumFeeRate = reservation.feePolicySnapshot.maximumRate(),
                    feeRemainder = feeCalculation.remainder,
                )
            }

        require(
            nextRemainingFeeReserveAmount <= reservation.remainingFeeReserveAmount,
        ) {
            "required fee reserve must not exceed remaining fee reserve"
        }

        val feeReserveAmountToReduce =
            Amount(
                reservation.remainingFeeReserveAmount.value -
                    nextRemainingFeeReserveAmount.value,
            )

        require(actualFeeAmount <= feeReserveAmountToReduce) {
            "actual trading fee must not exceed reserved fee amount"
        }

        val totalReservedAmountToReduce =
            Amount(
                Math.addExact(
                    tradeReserveAmountToReduce.value,
                    feeReserveAmountToReduce.value,
                ),
            )

        val totalHoldAmountToConsume =
            Amount(
                Math.addExact(
                    executionTradeAmount.value,
                    actualFeeAmount.value,
                ),
            )

        // 가격 개선분과 실제로 쓰지 않은 수수료 예약액을 available로 반환한다.
        val holdAmountToRelease =
            Amount(
                totalReservedAmountToReduce.value -
                    totalHoldAmountToConsume.value,
            )

        val updatedReservation =
            reservation.applyFill(
                filledQuantity = filledQuantity,
                tradeReserveAmountToReduce = tradeReserveAmountToReduce,
                feeReserveAmountToReduce = feeReserveAmountToReduce,
                nextFeeRemainder = feeCalculation.remainder,
            )

        return OrderFillSettlementPlan(
            updatedReservation = updatedReservation,
            reservedAmountToReduce = totalReservedAmountToReduce,
            holdAmountToConsume = totalHoldAmountToConsume,
            holdAmountToRelease = holdAmountToRelease,
            creditAssetId = market.baseAssetId,
            creditAmount = Amount(filledQuantity.value),
            feeAssetId = market.quoteAssetId,
            actualFeeAmount = actualFeeAmount,
        )
    }

    private fun calculateSell(
        market: MarketDefinition,
        reservation: OrderReservation,
        executionPrice: Price,
        filledQuantity: Quantity,
        liquidityRole: LiquidityRole,
    ): OrderFillSettlementPlan {
        require(reservation.assetId == market.baseAssetId) {
            "SELL reservation asset must be market base asset"
        }

        if (reservation.orderType == OrderType.LIMIT) {
            require(executionPrice >= requireNotNull(reservation.limitPrice)) {
                "SELL execution price must not be below limit price"
            }
        }

        val reservedAmountToReduce = Amount(filledQuantity.value)

        // SELL은 예약한 base 수량을 그대로 판매하므로 가격 개선 반환액이 없다.
        val holdAmountToRelease = Amount.ZERO

        val grossCreditAmount =
            calculateQuoteAmount(
                price = executionPrice,
                quantity = filledQuantity,
                baseAssetScale = market.baseAssetScale,
            )

        val feeCalculation =
            tradingFeeCalculator.calculateFee(
                feeBaseAmount = grossCreditAmount,
                feeRate = reservation.feePolicySnapshot.rateFor(liquidityRole),
                previousRemainder = reservation.feeRemainder,
            )

        val actualFeeAmount = feeCalculation.actualFeeAmount

        require(actualFeeAmount <= grossCreditAmount) {
            "actual trading fee must not exceed gross settlement amount"
        }

        val creditAmount =
            Amount(
                grossCreditAmount.value - actualFeeAmount.value,
            )

        val updatedReservation =
            reservation.applyFill(
                filledQuantity = filledQuantity,
                tradeReserveAmountToReduce = reservedAmountToReduce,
                feeReserveAmountToReduce = Amount.ZERO,
                nextFeeRemainder = feeCalculation.remainder,
            )

        return OrderFillSettlementPlan(
            updatedReservation = updatedReservation,
            reservedAmountToReduce = reservedAmountToReduce,
            holdAmountToConsume = reservedAmountToReduce,
            holdAmountToRelease = holdAmountToRelease,
            creditAssetId = market.quoteAssetId,
            creditAmount = creditAmount,
            feeAssetId = market.quoteAssetId,
            actualFeeAmount = actualFeeAmount,
        )
    }

    private fun calculateMarketBuy(
        market: MarketDefinition,
        reservation: OrderReservation,
        executionPrice: Price,
        filledQuantity: Quantity,
    ): OrderFillSettlementPlan {
        require(reservation.assetId == market.quoteAssetId) { "BUY reservation asset must be market quote asset" }
        val executionTradeAmount = calculateQuoteAmount(executionPrice, filledQuantity, market.baseAssetScale)
        val feeCalculation =
            tradingFeeCalculator.calculateFee(
                feeBaseAmount = executionTradeAmount,
                feeRate = reservation.feePolicySnapshot.rateFor(LiquidityRole.TAKER),
                previousRemainder = reservation.feeRemainder,
            )
        val totalSpend = Amount(Math.addExact(executionTradeAmount.value, feeCalculation.actualFeeAmount.value))
        val updatedReservation = reservation.applyMarketBuyFill(totalSpend, feeCalculation.remainder)
        return OrderFillSettlementPlan(
            updatedReservation = updatedReservation,
            reservedAmountToReduce = totalSpend,
            holdAmountToConsume = totalSpend,
            holdAmountToRelease = Amount.ZERO,
            creditAssetId = market.baseAssetId,
            creditAmount = Amount(filledQuantity.value),
            feeAssetId = market.quoteAssetId,
            actualFeeAmount = feeCalculation.actualFeeAmount,
        )
    }
}
