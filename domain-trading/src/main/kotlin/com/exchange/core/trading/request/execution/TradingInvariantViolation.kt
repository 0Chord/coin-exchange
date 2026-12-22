package com.exchange.core.trading.request.execution

/** 반영 전 검증 실패를 일정한 기준으로 분류한다. 원본 메시지나 원인 예외는 상태에 넣지 않는다. */
class TradingInvariantViolation(
    val reason: TradingInvariantReason,
    val stage: TradingExecutionPhase,
) : IllegalStateException("${reason.name}:${stage.name}")
