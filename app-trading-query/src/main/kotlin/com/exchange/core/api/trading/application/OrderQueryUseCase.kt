package com.exchange.core.api.trading.application

import com.exchange.core.api.trading.application.model.fill.OrderFillCursor
import com.exchange.core.api.trading.application.model.fill.OrderFillQueryResult
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.api.trading.application.model.order.OrderListQueryResult
import com.exchange.core.api.trading.application.model.order.OrderQueryResult

interface OrderQueryUseCase {
    fun get(
        marketId: String,
        orderId: String,
        minAdmissionSequence: Long = 0,
    ): OrderQueryResult

    fun getUserOrders(
        userId: String,
        limit: Int,
        beforeAdmissionSequence: Long?,
    ): OrderListQueryResult

    fun getFills(
        marketId: String,
        orderId: String,
        minAdmissionSequence: Long,
        limit: Int,
        after: OrderFillCursor?,
    ): OrderFillQueryResult

    fun getLatestSettledTrade(marketId: String): LatestSettledTradeQueryResult

    fun getOrderBook(marketId: String): PublicOrderBookQueryResult

    fun validateInput(
        marketId: String,
        orderId: String,
        minAdmissionSequence: Long,
    )

    fun validateUserOrderListInput(
        userId: String,
        limit: Int,
        beforeAdmissionSequence: Long?,
    )
}
