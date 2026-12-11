package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition

data class ReservedLimitBuy(
    override val limitPrice: Price,
    override val initialQuantity: Quantity,
    override val remainingQuantity: Quantity = initialQuantity,
) : ReservedOrder(OrderType.LIMIT, Side.BUY) {
    init {
        requireValidOrderQuantities(initialQuantity, remainingQuantity)
    }

    override fun matchesInitial(
        limitPrice: Price?,
        quantity: Quantity?,
        quoteBudget: Amount?,
    ): Boolean =
        limitPrice != null && this.limitPrice == limitPrice && quoteBudget == null &&
            quantity != null && initialQuantity == quantity && remainingQuantity == quantity

    override fun withRemainingQuantity(remainingQuantity: Quantity): ReservedLimitBuy = copy(remainingQuantity = remainingQuantity)

    override fun validateMarketUnits(market: MarketDefinition) {
        market.requireLimitOrderUnits(limitPrice, initialQuantity, remainingQuantity)
    }

    override fun validateExecution(
        executionPrice: Price,
        liquidityRole: LiquidityRole,
    ) {
        require(side.allowsExecutionPrice(limitPrice, executionPrice)) { "BUY execution price must not exceed limit price" }
    }

    override fun calculateRequirement(
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        feeReserveCalculator: TradingFeeReserveCalculator,
    ): ReservationRequirement {
        val tradeAmount = market.quoteAmount(limitPrice, initialQuantity)
        require(feePolicySnapshot.productType == FeeProductType.SPOT) {
            "BUY order funding requires a SPOT fee policy"
        }
        val feeAmount = feeReserveCalculator.calculateReserve(tradeAmount, feePolicySnapshot.maximumRate())
        require(feeAmount.value <= Long.MAX_VALUE - tradeAmount.value) {
            "BUY total required amount overflow"
        }
        return ReservationRequirement(market.quoteAssetId, tradeAmount, feeAmount)
    }
}
