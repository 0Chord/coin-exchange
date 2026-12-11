package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition

sealed class ReservedOrder(
    val orderType: OrderType,
    val side: Side,
) {
    open val limitPrice: Price? get() = null
    open val initialQuantity: Quantity? get() = null
    open val remainingQuantity: Quantity? get() = null
    open val quoteBudget: Amount? get() = null

    internal abstract fun matchesInitial(
        limitPrice: Price?,
        quantity: Quantity?,
        quoteBudget: Amount?,
    ): Boolean

    open fun withRemainingQuantity(remainingQuantity: Quantity): ReservedOrder =
        throw IllegalArgumentException("quantity fill requires a quantity order")

    internal abstract fun calculateRequirement(
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        feeReserveCalculator: TradingFeeReserveCalculator,
    ): ReservationRequirement

    internal abstract fun validateMarketUnits(market: MarketDefinition)

    internal open fun validateExecution(
        executionPrice: Price,
        liquidityRole: LiquidityRole,
    ) {
        require(liquidityRole == LiquidityRole.TAKER) { "market orders cannot be makers" }
    }

    companion object {
        internal fun fromRecord(
            side: Side,
            orderType: OrderType,
            limitPrice: Price?,
            initialQuantity: Quantity?,
            remainingQuantity: Quantity?,
            quoteBudget: Amount?,
        ): ReservedOrder {
            if (orderType == OrderType.MARKET && side == Side.BUY) {
                require(limitPrice == null && initialQuantity == null && remainingQuantity == null) {
                    "market BUY has a quote budget instead of a limit price or requested quantity"
                }
                return ReservedMarketBuy(requireNotNull(quoteBudget) { "market BUY must reserve its complete quote budget" })
            }

            val initial = requireNotNull(initialQuantity) { "initialQuantity must be positive" }
            val remaining = requireNotNull(remainingQuantity) { "remaining quantity must not exceed initial quantity" }
            require(quoteBudget == null) {
                if (orderType ==
                    OrderType.LIMIT
                ) {
                    "LIMIT orders cannot carry a quote budget"
                } else {
                    "quantity orders cannot carry a quote budget"
                }
            }

            if (orderType == OrderType.MARKET) {
                require(limitPrice == null) { "only LIMIT orders have a limit price" }
                return ReservedMarketSell(initial, remaining)
            }

            val price = requireNotNull(limitPrice) { "only LIMIT orders have a limit price" }
            return when (side) {
                Side.BUY -> ReservedLimitBuy(price, initial, remaining)
                Side.SELL -> ReservedLimitSell(price, initial, remaining)
            }
        }
    }
}

internal fun requireValidOrderQuantities(
    initialQuantity: Quantity,
    remainingQuantity: Quantity,
) {
    require(initialQuantity.value > 0) { "initialQuantity must be positive" }
    require(remainingQuantity <= initialQuantity) { "remaining quantity must not exceed initial quantity" }
}

internal fun MarketDefinition.requireLimitOrderUnits(
    price: Price,
    initialQuantity: Quantity,
    remainingQuantity: Quantity,
) {
    requireOrderUnits(price, initialQuantity)
    if (remainingQuantity != initialQuantity) {
        requireQuantityUnits(remainingQuantity)
    }
}
