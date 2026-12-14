package com.exchange.core.trading.request.execution

enum class TradingExecutionPhase {
    MATCHING_CANDIDATE,
    SETTLEMENT_INPUT_VALIDATION,
    SETTLEMENT_CANDIDATE,
    RESULT_VALIDATION,
    APPLY,
    COMPLETION,
}
