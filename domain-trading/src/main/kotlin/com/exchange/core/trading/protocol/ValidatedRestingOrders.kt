package com.exchange.core.trading.protocol

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.TradingOrderKey

/** 한 매칭 소유자가 검사한 대기 주문이다. 복구 파일에도 마켓 간 등록 순서를 그대로 기록한다. */
internal class ValidatedRestingOrders(
    val configuration: MatchingIntakeConfiguration,
) {
    private val orders = linkedMapOf<TradingOrderKey, FundsOrderDispatch>()
    val size: Int get() = orders.size

    operator fun get(
        marketId: MarketId,
        orderId: OrderId,
    ): FundsOrderDispatch? = orders[TradingOrderKey(marketId, orderId)]

    fun add(validated: ValidatedDispatch) {
        require(validated.configuration === configuration)
        val input = validated.input
        require(!input.isCancellation && input.order.canRest())
        val key = TradingOrderKey(input.stream.marketId, input.order.orderId)
        val previous = orders.putIfAbsent(key, input)
        require(previous == null) { "duplicate resting order" }
    }

    fun remove(origin: FundsOrderDispatch) {
        val removed = orders.remove(TradingOrderKey(origin.stream.marketId, origin.order.orderId))
        check(removed === origin) { "resting order origin differs" }
    }

    fun snapshot(): List<FundsOrderDispatch> = orders.values.toList()

    fun copyForReplay(marketId: MarketId): MutableMap<OrderId, FundsOrderDispatch> {
        val origins = linkedMapOf<OrderId, FundsOrderDispatch>()
        for ((key, input) in orders) {
            if (key.marketId == marketId) origins[key.orderId] = input
        }
        return origins
    }
}
