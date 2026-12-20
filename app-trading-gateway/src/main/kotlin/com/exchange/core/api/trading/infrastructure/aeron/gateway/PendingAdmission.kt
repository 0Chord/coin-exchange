package com.exchange.core.api.trading.infrastructure.aeron.gateway

import com.exchange.core.api.order.application.model.TradingAdmissionResult
import com.exchange.core.api.order.application.model.TradingOrderSubmission
import java.util.concurrent.CompletableFuture

/** 전송 스레드가 요청을 소유한다. HTTP 대기가 취소돼도 실제 응답과 종료 시점은 한 번만 기록한다. */
internal class PendingAdmission(
    val submission: TradingOrderSubmission,
    val enqueuedAt: Long,
    private val phaseDurations: LongArray?,
    private val metrics: GatewayMetrics,
) {
    val result = CompletableFuture<TradingAdmissionResult>()
    var bytes: ByteArray? = null
    var offered = false
    var selectedAt: Long? = null
    var firstOfferAt: Long? = null
    var offeredAt: Long? = null
    private var terminalRecorded = false
    private var completionTracked = false
    private var resultReadyAt = 0L

    fun recordDuration(
        phase: GatewayMetrics.Phase,
        elapsedNs: Long,
    ) {
        phaseDurations?.set(phase.ordinal, elapsedNs)
        metrics.duration(phase, elapsedNs)
    }

    fun startCompletion() {
        if (!completionTracked) {
            completionTracked = true
            metrics.completionStarted()
        }
    }

    fun recordResult(outcome: TradingAdmissionResult): Boolean {
        if (terminalRecorded) return false
        startCompletion()
        terminalRecorded = true
        resultReadyAt = System.nanoTime()
        recordDuration(GatewayMetrics.Phase.RESULT_READY, resultReadyAt - enqueuedAt)
        metrics.result(resultMetric(outcome))
        return true
    }

    private fun resultMetric(outcome: TradingAdmissionResult): GatewayMetrics.Result =
        when (outcome) {
            is TradingAdmissionResult.Accepted -> {
                GatewayMetrics.Result.ACCEPTED
            }

            is TradingAdmissionResult.Rejected -> {
                GatewayMetrics.Result.REJECTED
            }

            is TradingAdmissionResult.InvalidInput -> {
                GatewayMetrics.Result.INVALID
            }

            is TradingAdmissionResult.Unknown -> {
                when {
                    outcome.timedOut -> GatewayMetrics.Result.UNKNOWN_TIMEOUT
                    outcome.reason == "GATEWAY_CLOSED" -> GatewayMetrics.Result.UNKNOWN_CLOSED
                    else -> GatewayMetrics.Result.UNKNOWN_CONNECTION
                }
            }

            is TradingAdmissionResult.NotSubmitted -> {
                error("예약된 Pending은 미제출 결과로 완료하지 않습니다")
            }
        }

    fun completeFuture(outcome: TradingAdmissionResult) {
        val completionStartedAt = System.nanoTime()
        try {
            result.complete(outcome)
        } finally {
            val completedAt = System.nanoTime()
            recordDuration(GatewayMetrics.Phase.FUTURE_COMPLETION, completedAt - completionStartedAt)
            phaseDurations?.let { durations ->
                metrics.requestCompleted(
                    GatewayRequestTiming(
                        submission.order.userId.value,
                        submission.requestId,
                        submission.order.orderId.value,
                        enqueuedAt,
                        resultReadyAt,
                        completedAt,
                        GatewayMetrics.Phase.entries
                            .filter { durations[it.ordinal] >= 0 }
                            .associate { it.tag to durations[it.ordinal] },
                        admissionSequence = (outcome as? TradingAdmissionResult.Accepted)?.sequence,
                    ),
                )
            }
        }
    }
}
