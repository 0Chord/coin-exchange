package com.exchange.core.api.trading.infrastructure.aeron.telemetry

import com.exchange.core.trading.request.execution.TradingExecutionPhase
import com.exchange.core.trading.runtime.TradingExecutionObserver
import io.aeron.Publication
import org.agrona.concurrent.NanoClock

/** 서비스 스레드에서 재사용한다. 보관하는 observer에만 독립된 record와 duration 배열을 만든다. */
class TradingNodeCallbackCapture(
    private val nanoTime: NanoClock,
) : TradingExecutionObserver {
    private val starts = LongArray(TradingNodePhase.entries.size)
    private val active = BooleanArray(TradingNodePhase.entries.size)
    private val durations = LongArray(TradingNodePhase.entries.size) { -1 }
    var kind = TradingNodeCallbackKind.UNKNOWN
    var userId: String? = null
    var requestId: String? = null
    var sequence: Long? = null
    var executionOfferAttempts = 0
    var executionBackPressured = 0
    var executionAdminActions = 0
    var executionOfferPosition: Long? = null
    var replyAttempts = 0
    var replyBackPressured = 0
    var replyAdminActions = 0
    var replyOfferPosition: Long? = null
    var failed = false
    var timingErrors = 0
        private set
    private var clockReadable = true
    private var callbackStartedNs = 0L
    private var callbackCompletedNs = 0L
    private var callbackStartReadable = false
    private var callbackEndReadable = false
    private var completed = false

    init {
        begin(TradingNodePhase.CALLBACK)
    }

    fun reset() {
        active.fill(false)
        durations.fill(-1)
        kind = TradingNodeCallbackKind.UNKNOWN
        userId = null
        requestId = null
        sequence = null
        executionOfferAttempts = 0
        executionBackPressured = 0
        executionAdminActions = 0
        executionOfferPosition = null
        replyAttempts = 0
        replyBackPressured = 0
        replyAdminActions = 0
        replyOfferPosition = null
        failed = false
        timingErrors = 0
        clockReadable = true
        callbackStartReadable = false
        callbackEndReadable = false
        completed = false
        begin(TradingNodePhase.CALLBACK)
    }

    fun complete() {
        if (completed) return
        end(TradingNodePhase.CALLBACK)
        completed = true
    }

    internal fun durationsForMetrics(): LongArray = durations

    fun begin(phase: TradingNodePhase) {
        val now = readClock()
        if (!clockReadable) return
        starts[phase.ordinal] = now
        active[phase.ordinal] = true
        if (phase == TradingNodePhase.CALLBACK) {
            callbackStartedNs = now
            callbackStartReadable = true
        }
    }

    fun end(phase: TradingNodePhase) {
        if (!active[phase.ordinal]) return
        val start = starts[phase.ordinal]
        active[phase.ordinal] = false
        val end = readClock()
        if (!clockReadable) return
        if (phase == TradingNodePhase.CALLBACK) {
            callbackCompletedNs = end
            callbackEndReadable = true
        }
        val elapsed = end - start
        if (elapsed < 0) {
            timingErrors++
        } else {
            durations[phase.ordinal] = if (durations[phase.ordinal] < 0) elapsed else durations[phase.ordinal] + elapsed
        }
    }

    fun executionOffer(position: Long) {
        when (position) {
            Publication.BACK_PRESSURED -> executionBackPressured++
            Publication.ADMIN_ACTION -> executionAdminActions++
            else -> if (position > 0) executionOfferPosition = position
        }
    }

    fun replyOffer(position: Long) {
        when (position) {
            Publication.BACK_PRESSURED -> replyBackPressured++
            Publication.ADMIN_ACTION -> replyAdminActions++
            else -> if (position > 0) replyOfferPosition = position
        }
    }

    override fun onPhaseStarted(
        admissionSequence: Long,
        phase: TradingExecutionPhase,
    ) {
        if (sequence != admissionSequence) timingErrors++
        begin(nodePhase(phase))
    }

    override fun onPhaseCompleted(
        admissionSequence: Long,
        phase: TradingExecutionPhase,
        failure: Throwable?,
    ) {
        end(nodePhase(phase))
    }

    fun finish(
        position: Long,
        role: String,
        replyStatus: String?,
    ): TradingNodeCallbackTelemetry {
        complete()
        return TradingNodeCallbackTelemetry(
            kind,
            userId,
            requestId,
            sequence,
            position,
            role,
            durations.copyOf(),
            executionOfferAttempts,
            executionBackPressured,
            executionAdminActions,
            executionOfferPosition,
            replyAttempts,
            replyBackPressured,
            replyAdminActions,
            replyOfferPosition,
            replyStatus,
            failed,
            timingErrors,
            if (callbackStartReadable) callbackStartedNs else null,
            if (callbackEndReadable) callbackCompletedNs else null,
        )
    }

    private fun readClock(): Long {
        clockReadable = true
        return try {
            nanoTime.nanoTime()
        } catch (_: Exception) {
            clockReadable = false
            timingErrors++
            0
        }
    }

    private fun nodePhase(phase: TradingExecutionPhase): TradingNodePhase =
        when (phase) {
            TradingExecutionPhase.MATCHING_CANDIDATE -> TradingNodePhase.MATCHING_CANDIDATE
            TradingExecutionPhase.SETTLEMENT_INPUT_VALIDATION -> TradingNodePhase.SETTLEMENT_INPUT_VALIDATION
            TradingExecutionPhase.SETTLEMENT_CANDIDATE -> TradingNodePhase.SETTLEMENT_CANDIDATE
            TradingExecutionPhase.RESULT_VALIDATION -> TradingNodePhase.RESULT_VALIDATION
            TradingExecutionPhase.APPLY -> TradingNodePhase.EXECUTION_APPLY
            TradingExecutionPhase.COMPLETION -> TradingNodePhase.COMPLETION
        }
}
