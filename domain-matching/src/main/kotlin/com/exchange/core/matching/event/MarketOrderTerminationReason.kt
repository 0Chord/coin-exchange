package com.exchange.core.matching.event

/** 시장가가 더 이상 대기하지 않는 이유. 예산형 BUY에 수량 달성률을 만들지 않는다. */
enum class MarketOrderTerminationReason {
    QUANTITY_FILLED,
    BUDGET_EXHAUSTED,
    NO_LIQUIDITY,
    PRICE_PROTECTION,
    ORDER_AMOUNT_OUT_OF_RANGE,
}
