package com.exchange.core.api.trading.infrastructure.aeron.telemetry

/** 완료된 capture는 호출 중에만 빌려 쓴다. 외부 observer에는 독립된 record를 전달한다. */
interface CompletedCaptureSink {
    fun recordCompleted(
        capture: TradingNodeCallbackCapture,
        position: Long,
        role: String,
        replyStatus: String?,
    )
}
