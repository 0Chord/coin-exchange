package com.exchange.core.trading.protocol.result

enum class MatchingOrderDisposition {
    RESTING,
    TERMINAL,
    NOT_EXECUTED,
    CANCELLED,
    MARKET_TERMINATED,
    IOC_TERMINATED,
    FOK_TERMINATED,
    EXPIRED,
}
