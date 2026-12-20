package com.exchange.core.api.trading.infrastructure.aeron.telemetry

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.noop.NoopCounter
import io.micrometer.core.instrument.noop.NoopGauge
import io.micrometer.core.instrument.noop.NoopTimer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 고정된 phase만 태그로 사용한다. 요청 ID·sequence·position을 운영 metric label로 보관하지 않는다. */
class TradingNodeMetrics(
    registry: MeterRegistry,
    asynchronous: Boolean = false,
    queueCapacity: Int = 4096,
    private val dropOnSaturation: Boolean = false,
    onFatal: (Error) -> Unit = {},
) : TradingNodeTelemetry,
    CompletedCaptureSink,
    AutoCloseable {
    private val degraded = AtomicInteger()
    private val recordingFailures = AtomicLong()
    private val droppedSamples = AtomicLong()
    private var timers: List<Timer> = emptyList()
    private var callbacks: Map<TradingNodeCallbackKind, Counter> = emptyMap()
    private var failures: Counter? = null
    private var executionAttempts: Counter? = null
    private var replyAttempts: Counter? = null
    private var handoffFallbacks: Counter? = null

    init {
        try {
            val gauge = Gauge.builder("$PREFIX.degraded", degraded) { it.get().toDouble() }.register(registry)
            Gauge.builder("$PREFIX.dropped_samples", droppedSamples) { it.get().toDouble() }.register(registry)
            failures = Counter.builder("$PREFIX.observation_failures").register(registry)
            timers =
                TradingNodePhase.entries.map { phase ->
                    Timer.builder(DURATION).tag("phase", phase.tag).register(registry)
                }
            callbacks =
                TradingNodeCallbackKind.entries.associateWith { kind ->
                    Counter.builder(CALLBACKS).tag("kind", kind.name.lowercase()).register(registry)
                }
            executionAttempts = Counter.builder("$PREFIX.offer_attempts").tag("target", "execution").register(registry)
            replyAttempts = Counter.builder("$PREFIX.offer_attempts").tag("target", "reply").register(registry)
            handoffFallbacks = Counter.builder("$PREFIX.handoff_fallbacks").register(registry)
            check(
                gauge !is NoopGauge && timers.none { it is NoopTimer } &&
                    (
                        callbacks.values +
                            listOfNotNull(
                                failures,
                                executionAttempts,
                                replyAttempts,
                                handoffFallbacks,
                            )
                    ).none { it is NoopCounter },
            ) {
                "노드 운영 지표가 비활성화되어 있습니다"
            }
        } catch (_: RuntimeException) {
            markFailure()
        }
    }

    private val pendingFatal = AtomicReference<Error?>()
    private val handoff =
        if (asynchronous) {
            TradingNodeMetricHandoff(queueCapacity, ::recordDurations, ::markFailure) { error ->
                pendingFatal.compareAndSet(null, error)
                onFatal(error)
            }
        } else {
            null
        }

    override val isOperational: Boolean get() = degraded.get() == 0
    override val failureCount: Long get() = recordingFailures.get()

    /** 운영 지표 내보내기를 위한 읽기 장벽이다. 측정 대상 처리가 모두 끝난 뒤 호출한다. */
    fun awaitRecorded() {
        pendingFatal.get()?.let { throw it }
        try {
            handoff?.awaitRecorded()
        } catch (failure: Throwable) {
            pendingFatal.get()?.let { throw it }
            throw failure
        }
        pendingFatal.get()?.let { throw it }
    }

    override fun close() {
        try {
            handoff?.close()
        } catch (failure: Throwable) {
            pendingFatal.get()?.let { throw it }
            throw failure
        }
        pendingFatal.get()?.let { throw it }
    }

    override fun record(value: TradingNodeCallbackTelemetry) {
        awaitRecorded()
        recordDurations(value.kind, value.phaseDurationsNs, value.executionOfferAttempts, value.replyAttempts, value.timingErrors)
    }

    /** 느린 지표 처리가 정산을 막지 않게 한다. 표본을 놓치면 손실량을 따로 기록한다. */
    override fun recordCompleted(
        capture: TradingNodeCallbackCapture,
        position: Long,
        role: String,
        replyStatus: String?,
    ) {
        pendingFatal.get()?.let { throw it }
        val queue = handoff
        if (queue == null) {
            recordDurations(
                capture.kind,
                capture.durationsForMetrics(),
                capture.executionOfferAttempts,
                capture.replyAttempts,
                capture.timingErrors,
            )
        } else {
            val queued =
                queue.offer(
                    capture.kind,
                    capture.durationsForMetrics(),
                    capture.executionOfferAttempts,
                    capture.replyAttempts,
                    capture.timingErrors,
                )
            if (!queued) {
                if (dropOnSaturation) {
                    droppedSamples.incrementAndGet()
                    degraded.set(1)
                    return
                }
                try {
                    awaitRecorded()
                } catch (failure: Exception) {
                    markFailure()
                    throw failure
                }
                try {
                    handoffFallbacks?.increment()
                } catch (_: RuntimeException) {
                    markFailure()
                }
                recordDurations(
                    capture.kind,
                    capture.durationsForMetrics(),
                    capture.executionOfferAttempts,
                    capture.replyAttempts,
                    capture.timingErrors,
                )
            }
        }
    }

    /** 대기열 포화 후에도 수집을 계속하고, 계측 자체가 실패했을 때만 기록을 중단한다. */
    private fun recordDurations(
        kind: TradingNodeCallbackKind,
        durationsNs: LongArray,
        executionOfferAttempts: Int,
        replyOfferAttempts: Int,
        timingErrors: Int,
    ) {
        try {
            if (recordingFailures.get() != 0L) return
            var ordinal = 0
            while (ordinal < durationsNs.size) {
                val duration = durationsNs[ordinal]
                if (duration >= 0) timers[ordinal].record(duration, TimeUnit.NANOSECONDS)
                ordinal++
            }
            callbacks.getValue(kind).increment()
            executionAttempts?.increment(executionOfferAttempts.toDouble())
            replyAttempts?.increment(replyOfferAttempts.toDouble())
            if (timingErrors > 0) {
                recordingFailures.addAndGet(timingErrors.toLong())
                failures?.increment(timingErrors.toDouble())
                degraded.set(1)
            }
        } catch (_: RuntimeException) {
            markFailure()
        }
    }

    private fun markFailure() {
        recordingFailures.incrementAndGet()
        degraded.set(1)
        try {
            failures?.increment()
        } catch (_: RuntimeException) {
        }
    }

    companion object {
        const val PREFIX = "exchange.trading.node"
        const val DURATION = "$PREFIX.duration"
        const val CALLBACKS = "$PREFIX.callbacks"
    }
}
