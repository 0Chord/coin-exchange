package com.exchange.core.matching.processor

/** 사전 작업이나 매칭을 마쳤다면 이미 반영한 변경이 남을 수 있어 같은 마켓의 후속 처리를 막는다. */
internal enum class MarketCommandStage(
    val haltMarketOnFailure: Boolean,
) {
    PREPARING(false),
    MATCHING_WITHOUT_PREPARATION(false),
    MATCHING_AFTER_PREPARATION(true),
    HANDLING_EVENTS(true),
}
