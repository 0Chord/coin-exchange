package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition

class OrderReservationCalculator(
    private val feeReserveCalculator: TradingFeeReserveCalculator,
) {
    fun open(
        market: MarketDefinition,
        orderId: OrderId,
        userId: UserId,
        side: Side,
        price: Price?,
        quantity: Quantity?,
        feePolicySnapshot: TradingFeePolicySnapshot,
        orderType: OrderType = OrderType.LIMIT,
        quoteBudget: Amount? = null,
    ): OrderReservation {
        val order = orderForReservation(market, side, price, quantity, orderType, quoteBudget)
        val requirement = order.calculateRequirement(market, feePolicySnapshot, feeReserveCalculator)
        return OrderReservation.create(
            marketId = market.marketId,
            orderId = orderId,
            userId = userId,
            order = order,
            requirement = requirement,
            feePolicySnapshot = feePolicySnapshot,
        )
    }

    /**
     * 지정가 매수는 대금과 수수료, 시장가 매수는 수수료를 포함한 [quoteBudget], 매도는 판매 수량을 예약한다.
     * 지정가 주문의 대금은 quote 자산의 최소 단위와 Long 범위에 맞아야 한다.
     */
    fun calculate(
        market: MarketDefinition,
        side: Side,
        price: Price?,
        quantity: Quantity?,
        feePolicySnapshot: TradingFeePolicySnapshot,
        orderType: OrderType = OrderType.LIMIT,
        quoteBudget: Amount? = null,
    ): ReservationRequirement {
        val order = orderForReservation(market, side, price, quantity, orderType, quoteBudget)
        return order.calculateRequirement(market, feePolicySnapshot, feeReserveCalculator)
    }

    private fun orderForReservation(
        market: MarketDefinition,
        side: Side,
        price: Price?,
        quantity: Quantity?,
        orderType: OrderType,
        quoteBudget: Amount?,
    ): ReservedOrder {
        if (orderType == OrderType.MARKET) {
            require(market.supportsMarketOrders()) { "market orders require configured price protection" }
        }
        val order = ReservedOrder.fromRecord(side, orderType, price, quantity, quantity, quoteBudget)
        order.validateMarketUnits(market)
        return order
    }
}
