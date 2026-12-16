package com.exchange.core.api.trading.application.model

enum class OrderQueryCode {
    ORDER_FOUND,
    ORDER_LIST_FOUND,
    LATEST_SETTLED_TRADE,
    NO_SETTLED_TRADE_AS_OF,
    CANDLES_FOUND,
    ORDER_BOOK_FOUND,
    QUERY_CATCHING_UP,
    ORDER_NOT_FOUND_AS_OF,
    QUERY_NOT_READY,
    QUERY_UNAVAILABLE,
    QUERY_INCONSISTENT,
}
