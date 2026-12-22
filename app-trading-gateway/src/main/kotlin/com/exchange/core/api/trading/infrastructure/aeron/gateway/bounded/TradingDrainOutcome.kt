package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

enum class TradingDrainOutcome {
    COMPLETED,
    TIMED_OUT,
    UNCONFIRMED,
}
