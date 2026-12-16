package com.exchange.core.api.trading.infrastructure.aeron.service

import com.exchange.core.api.trading.infrastructure.aeron.telemetry.TradingNodeCallbackCapture
import com.exchange.core.api.trading.infrastructure.aeron.telemetry.TradingNodeCallbackKind
import com.exchange.core.api.trading.infrastructure.aeron.telemetry.TradingNodePhase
import com.exchange.core.api.trading.infrastructure.aeron.telemetry.TradingNodeTelemetry
import com.exchange.core.api.trading.infrastructure.aeron.telemetry.recordCallback
import io.aeron.cluster.service.Cluster
import org.agrona.concurrent.NanoClock

internal class FundingServiceRuntime(
    private var telemetry: TradingNodeTelemetry,
    private var telemetryNanoTime: NanoClock,
) {
    val clock: NanoClock get() = telemetryNanoTime
    lateinit var cluster: Cluster
        private set
    val attached: Boolean get() = this::cluster.isInitialized
    var malformedMessages = 0L
    var callbackCapture: TradingNodeCallbackCapture? = null
        private set
    private var reusableCallbackCapture: TradingNodeCallbackCapture? = null
    private var telemetryRecordingFailures = 0L
    val telemetryOperational: Boolean get() = telemetryRecordingFailures == 0L && telemetry.isOperational
    val telemetryFailureCount: Long get() = telemetryRecordingFailures + telemetry.failureCount

    @Volatile
    var observation: FundingObservation? = null

    @Volatile
    var tradingReady: Boolean = false

    fun attach(cluster: Cluster) {
        check(!attached)
        this.cluster = cluster
    }

    /** 노드 시작 전 composition만 허용한다. 서비스 스레드의 callback 관측자를 실행 중 교체하지 않는다. */
    fun attachTelemetry(
        observer: TradingNodeTelemetry,
        nanoTime: NanoClock = telemetryNanoTime,
    ) {
        check(!this::cluster.isInitialized) { "노드 계측은 onStart 전에만 연결할 수 있습니다" }
        telemetry = if (telemetry === TradingNodeTelemetry.NONE) observer else TradingNodeTelemetry.compose(telemetry, observer)
        telemetryNanoTime = nanoTime
    }

    fun rejectMessage(reason: String) {
        callbackCapture?.kind = TradingNodeCallbackKind.MALFORMED
        malformedMessages++
        observation =
            FundingObservation(
                cluster.logPosition(),
                null,
                null,
                malformedMessages = malformedMessages,
                replyStatus = reason,
            )
    }

    fun beginCapture(): TradingNodeCallbackCapture? {
        val capture =
            if (telemetry === TradingNodeTelemetry.NONE) {
                null
            } else {
                val reusable = reusableCallbackCapture
                reusableCallbackCapture = null
                if (reusable == null) TradingNodeCallbackCapture(telemetryNanoTime) else reusable.also { it.reset() }
            }
        callbackCapture = capture
        return capture
    }

    fun finishCapture(
        outerCapture: TradingNodeCallbackCapture?,
        capture: TradingNodeCallbackCapture?,
        callbackFailure: Throwable?,
    ) {
        callbackCapture = outerCapture
        if (capture != null) {
            try {
                capture.complete()
                val applied = observation
                recordCallback(telemetry, capture, applied?.position ?: 0, applied?.appliedRole ?: "UNKNOWN", applied?.replyStatus)
            } catch (_: Exception) {
                telemetryRecordingFailures++
            } catch (observerFailure: Error) {
                val original = callbackFailure
                if (original == null) throw observerFailure
                if (observerFailure !== original) original.addSuppressed(observerFailure)
            } finally {
                reusableCallbackCapture = capture
            }
        }
    }

    inline fun <T> measure(
        phase: TradingNodePhase,
        action: () -> T,
    ): T {
        val capture = callbackCapture
        capture?.begin(phase)
        return try {
            action()
        } finally {
            capture?.end(phase)
        }
    }
}
