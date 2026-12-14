package com.exchange.core.trading.protocol

enum class MatchingIntakeStatus {
    APPLIED,
    DUPLICATE,
    PRUNED,
    CONTENT_CONFLICT,
    GAP,
    BUSY,
    INVALID_STREAM,
    INVALID_INPUT,
    SEQUENCE_EXHAUSTED,
}
