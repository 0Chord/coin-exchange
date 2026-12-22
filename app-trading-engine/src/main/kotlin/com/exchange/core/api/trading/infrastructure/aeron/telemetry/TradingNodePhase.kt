package com.exchange.core.api.trading.infrastructure.aeron.telemetry

enum class TradingNodePhase(
    val tag: String,
) {
    CALLBACK("callback"),
    DECODE("decode"),
    FUNDING_APPLY("funding_apply"),
    ADMISSION_CONTEXT("admission_context"),
    ADMISSION_APPLY("admission_apply"),
    EXECUTION_ENCODE("execution_encode"),
    EXECUTION_OFFER("execution_offer"),
    REPLY_ENCODE("reply_encode"),
    REPLY_OFFER("reply_offer"),
    EXECUTION_TOTAL("execution_total"),
    MATCHING_CANDIDATE("matching_candidate"),
    SETTLEMENT_INPUT_VALIDATION("settlement_input_validation"),
    SETTLEMENT_CANDIDATE("settlement_candidate"),
    RESULT_VALIDATION("result_validation"),
    EXECUTION_APPLY("execution_apply"),
    COMPLETION("completion"),
}
