package com.exchange.core.api.trading.infrastructure.aeron.telemetry

/** 단일 서비스 스레드의 선택적 관측자다. 구현은 업무 상태를 변경하거나 동기 I/O를 해서는 안 된다. */
fun interface TradingNodeTelemetry {
    fun record(value: TradingNodeCallbackTelemetry)

    val isOperational: Boolean get() = true
    val failureCount: Long get() = 0

    companion object {
        val NONE = TradingNodeTelemetry { }

        fun compose(
            first: TradingNodeTelemetry,
            second: TradingNodeTelemetry,
        ): TradingNodeTelemetry =
            object : TradingNodeTelemetry, CompletedCaptureSink {
                private var recordingFailures = 0L
                override val isOperational: Boolean get() = recordingFailures == 0L && first.isOperational && second.isOperational
                override val failureCount: Long get() = recordingFailures + first.failureCount + second.failureCount

                override fun recordCompleted(
                    capture: TradingNodeCallbackCapture,
                    position: Long,
                    role: String,
                    replyStatus: String?,
                ) {
                    try {
                        recordCallback(first, capture, position, role, replyStatus)
                    } catch (_: Exception) {
                        recordingFailures++
                    }
                    try {
                        recordCallback(second, capture, position, role, replyStatus)
                    } catch (_: Exception) {
                        recordingFailures++
                    }
                }

                override fun record(value: TradingNodeCallbackTelemetry) {
                    try {
                        first.record(value)
                    } catch (_: Exception) {
                        recordingFailures++
                    }
                    try {
                        second.record(value)
                    } catch (_: Exception) {
                        recordingFailures++
                    }
                }
            }
    }
}

internal fun recordCallback(
    telemetry: TradingNodeTelemetry,
    capture: TradingNodeCallbackCapture,
    position: Long,
    role: String,
    replyStatus: String?,
) {
    if (telemetry is CompletedCaptureSink) {
        telemetry.recordCompleted(capture, position, role, replyStatus)
    } else {
        telemetry.record(capture.finish(position, role, replyStatus))
    }
}
