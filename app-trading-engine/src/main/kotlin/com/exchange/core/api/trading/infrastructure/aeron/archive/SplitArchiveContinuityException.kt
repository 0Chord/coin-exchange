package com.exchange.core.api.trading.infrastructure.aeron.archive

/** 과거 읽기와 이어지지 않는 것으로 확인한 확정 기록이다. */
class SplitArchiveContinuityException(
    message: String,
) : IllegalStateException(message)
