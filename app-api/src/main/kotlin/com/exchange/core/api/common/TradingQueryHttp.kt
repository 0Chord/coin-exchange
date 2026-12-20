package com.exchange.core.api.common

import com.exchange.core.api.trading.application.model.OrderQueryCode
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException

internal object TradingQueryHttp {
    fun failure(error: RuntimeException): OrderQueryCode =
        when (error) {
            is TransactionException, is DataAccessException -> OrderQueryCode.QUERY_UNAVAILABLE
            else -> throw error
        }

    fun status(code: OrderQueryCode): Int =
        when (code) {
            OrderQueryCode.ORDER_FOUND, OrderQueryCode.LATEST_SETTLED_TRADE, OrderQueryCode.NO_SETTLED_TRADE_AS_OF -> 200
            OrderQueryCode.ORDER_LIST_FOUND, OrderQueryCode.CANDLES_FOUND, OrderQueryCode.ORDER_BOOK_FOUND -> 200
            OrderQueryCode.QUERY_CATCHING_UP -> 202
            OrderQueryCode.ORDER_NOT_FOUND_AS_OF -> 404
            OrderQueryCode.QUERY_NOT_READY, OrderQueryCode.QUERY_UNAVAILABLE, OrderQueryCode.QUERY_INCONSISTENT -> 503
        }
}
