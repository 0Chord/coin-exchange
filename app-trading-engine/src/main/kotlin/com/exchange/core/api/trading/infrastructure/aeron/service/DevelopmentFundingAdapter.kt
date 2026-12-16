package com.exchange.core.api.trading.infrastructure.aeron.service

import com.exchange.core.api.market.application.model.ConfiguredMarket
import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.trading.infrastructure.aeron.snapshot.TradingSnapshotPersistence
import com.exchange.core.api.trading.infrastructure.aeron.telemetry.TradingNodeTelemetry
import com.exchange.core.trading.history.checkpoint.TradingRecoveryState
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.runtime.TradingSnapshot
import com.exchange.core.trading.runtime.TradingState
import io.aeron.ExclusivePublication
import io.aeron.Image
import io.aeron.cluster.codecs.CloseReason
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import io.aeron.cluster.service.ClusteredService
import io.aeron.logbuffer.Header
import org.agrona.DirectBuffer
import org.agrona.concurrent.AgentTerminationException
import org.agrona.concurrent.NanoClock
import org.agrona.concurrent.SystemNanoClock
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 확정 callback에서 같은 코어에 동기 적용하고, 이미 만든 결과의 전달만 재시도한다. */
class DevelopmentFundingAdapter(
    private val state: TradingState,
    maxReplyAttempts: Int = 100,
    replyTimeoutNs: Long = 100_000_000,
    markets: MarketRegistry = MarketRegistry(listOf(ConfiguredMarket.BTC_USDT)),
    serviceId: Int = 0,
    maxExecutionOfferAttempts: Int = 1_000,
    executionOfferTimeoutNs: Long = 1_000_000_000,
    telemetry: TradingNodeTelemetry = TradingNodeTelemetry.NONE,
    telemetryNanoTime: NanoClock = SystemNanoClock.INSTANCE,
    private val snapshots: TradingSnapshotPersistence? = null,
    boundedManifest: TradingClusterManifest? = null,
    trustedBoundedControl: Boolean = false,
    private val onFatal: (Throwable) -> Unit,
) : ClusteredService {
    private val runtime = FundingServiceRuntime(telemetry, telemetryNanoTime)
    private val cluster: Cluster get() = runtime.cluster
    private val publication =
        FundingPublication(runtime, maxReplyAttempts, replyTimeoutNs, maxExecutionOfferAttempts, executionOfferTimeoutNs)
    private val development = DevelopmentFundingHandler(runtime, state, publication, markets, serviceId)
    private val bounded = boundedManifest?.let { BoundedFundingHandler(runtime, state, publication, serviceId, it, trustedBoundedControl) }
    private var snapshotInProgress = false
    private var fatalCause: Throwable? = null
    private lateinit var serviceThread: Thread
    private val observationCaptures = ArrayDeque<CompletableFuture<FundingObservation?>>()
    private val recoveryCaptures = ArrayDeque<CompletableFuture<TradingRecoveryState>>()

    val telemetryOperational: Boolean get() = runtime.telemetryOperational
    val telemetryFailureCount: Long get() = runtime.telemetryFailureCount
    val observation: FundingObservation? get() = runtime.observation
    val tradingReady: Boolean get() = started && runtime.tradingReady

    @Volatile
    var started: Boolean = false
        private set

    init {
        require(maxReplyAttempts > 0) { "응답 재시도 횟수는 양수여야 합니다" }
        require(replyTimeoutNs > 0) { "응답 재시도 기한은 양수여야 합니다" }
        require(serviceId in 0..127) { "서비스 ID 범위를 벗어났습니다" }
        require(maxExecutionOfferAttempts > 0 && executionOfferTimeoutNs > 0) { "실행 제출의 유한 재시도 한도가 필요합니다" }
    }

    fun attachTelemetry(
        observer: TradingNodeTelemetry,
        nanoTime: NanoClock = runtime.clock,
    ) {
        runtime.attachTelemetry(observer, nanoTime)
    }

    override fun onStart(
        cluster: Cluster,
        snapshotImage: Image?,
    ) {
        if (runtime.attached) fail(IllegalStateException("종료한 개발 서비스를 다시 시작할 수 없습니다"))
        runtime.attach(cluster)
        serviceThread = Thread.currentThread()
        if (snapshotImage != null) {
            snapshotInProgress = true
            try {
                val persistence = snapshots ?: throw UnsupportedOperationException("Snapshot 저장소가 연결되지 않았습니다")
                runtime.malformedMessages = persistence.restore(state, snapshotImage, cluster)
                runtime.observation =
                    FundingObservation(
                        cluster.logPosition(),
                        null,
                        null,
                        malformedMessages = runtime.malformedMessages,
                        replyStatus = "RESTORED_SNAPSHOT",
                    )
            } catch (failure: Throwable) {
                fail(failure)
            } finally {
                snapshotInProgress = false
            }
        }
        cluster.timeUnit()?.let { requireMillisecondClock(it) }
        started = true
        runtime.tradingReady = bounded == null || state.lifecycle == TradingLifecycle.RUNNING
    }

    override fun onSessionMessage(
        session: ClientSession?,
        timestamp: Long,
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
        header: Header,
    ) {
        ensureRunning()
        requireMillisecondClock(cluster.timeUnit())
        val previous = runtime.callbackCapture
        val capture = runtime.beginCapture()
        var failure: Throwable? = null
        try {
            if (bounded != null) {
                bounded.handle(session, timestamp, buffer, offset, length)
            } else {
                development.handle(session, timestamp, buffer, offset, length)
            }
        } catch (error: Throwable) {
            failure = error
            capture?.failed = true
            fail(error)
        } finally {
            runtime.finishCapture(previous, capture, failure)
        }
    }

    fun captureRecoveryState(): CompletableFuture<TradingRecoveryState> {
        check(bounded != null) { "recovery capture requires bounded owner" }
        val result = CompletableFuture<TradingRecoveryState>()
        synchronized(recoveryCaptures) {
            if (!started) {
                return CompletableFuture.failedFuture(IllegalStateException("개발 자금 서비스가 준비되지 않았습니다", fatalCause))
            }
            if (Thread.currentThread() !== serviceThread || snapshotInProgress) {
                check(recoveryCaptures.size < 16) { "recovery capture queue is full" }
                recoveryCaptures.addLast(result)
                return result
            }
        }
        try {
            result.complete(state.recoveryState())
        } catch (error: Throwable) {
            result.completeExceptionally(error)
        }
        return result
    }

    /** 외부 조회는 서비스 스레드의 다음 유휴 작업에서 불변 복사본을 받는다. 일반 명령은 이 요청을 만들지 않는다. */
    fun captureObservation(): CompletableFuture<FundingObservation?> {
        val capture = CompletableFuture<FundingObservation?>()
        synchronized(observationCaptures) {
            if (!started) {
                capture.completeExceptionally(IllegalStateException("개발 자금 서비스가 준비되지 않았습니다"))
            } else if (Thread.currentThread() === serviceThread && !snapshotInProgress) {
                completeCapture(capture)
            } else if (observationCaptures.size >= 16) {
                capture.completeExceptionally(IllegalStateException("상태 관찰 요청 버퍼가 가득 찼습니다"))
            } else {
                observationCaptures.addLast(capture)
            }
        }
        return capture
    }

    /** callback과 doBackgroundWork 안에서만 읽는다. 반환값은 이후 업무 쓰기로 바뀌지 않는다. */
    fun captureSnapshotOnServiceThread(): TradingSnapshot {
        check(this::serviceThread.isInitialized && Thread.currentThread() === serviceThread) { "상태 복사는 서비스 스레드에서만 가능합니다" }
        check(started) { "개발 자금 서비스가 준비되지 않았습니다" }
        check(!snapshotInProgress) { "영구 Snapshot 처리 중에는 상태 관찰을 미룹니다" }
        return state.snapshot()
    }

    private fun completeCapture(capture: CompletableFuture<FundingObservation?>) {
        if (capture.isCancelled) return
        try {
            val current = runtime.observation
            val captured =
                if (bounded != null || current == null || current.failure != null ||
                    (
                        current.result == null && current.admissionResult == null && current.executionCompletion == null &&
                            current.replyStatus != "RESTORED_SNAPSHOT"
                    )
                ) {
                    current
                } else {
                    current.copy(snapshot = captureSnapshotOnServiceThread())
                }
            capture.complete(captured)
        } catch (error: Throwable) {
            capture.completeExceptionally(error)
        }
    }

    private fun rejectCaptures(error: Throwable) {
        val recoveries = synchronized(recoveryCaptures) { recoveryCaptures.toList().also { recoveryCaptures.clear() } }
        val observations = synchronized(observationCaptures) { observationCaptures.toList().also { observationCaptures.clear() } }
        recoveries.forEach { it.completeExceptionally(error) }
        observations.forEach { it.completeExceptionally(error) }
    }

    private fun ensureRunning() {
        fatalCause?.let { throw AgentTerminationException("개발 자금 서비스가 이미 실패했습니다", it) }
        if (!started) fail(IllegalStateException("개발 자금 서비스가 준비되지 않았습니다"))
    }

    private fun fail(error: Throwable): Nothing {
        fatalCause = error
        started = false
        rejectCaptures(error)
        runtime.observation =
            FundingObservation(
                position = if (runtime.attached) cluster.logPosition() else 0,
                snapshot = null,
                result = null,
                failure = "${error.javaClass.simpleName}: ${error.message}",
                malformedMessages = runtime.malformedMessages,
                blocked = state.isBlocked,
            )
        try {
            onFatal(error)
        } catch (notificationError: Throwable) {
            if (notificationError !== error) error.addSuppressed(notificationError)
        }
        throw AgentTerminationException("개발 자금 서비스를 중단합니다", error)
    }

    override fun onTakeSnapshot(snapshotPublication: ExclusivePublication) {
        ensureRunning()
        snapshotInProgress = true
        try {
            val persistence = snapshots ?: throw UnsupportedOperationException("Snapshot 저장소가 연결되지 않았습니다")
            persistence.save(state, snapshotPublication, cluster, runtime.malformedMessages)
        } catch (failure: Throwable) {
            fail(failure)
        } finally {
            snapshotInProgress = false
        }
    }

    override fun onSessionOpen(
        session: ClientSession,
        timestamp: Long,
    ) = Unit

    override fun onSessionClose(
        session: ClientSession,
        timestamp: Long,
        closeReason: CloseReason,
    ) = Unit

    override fun onTimerEvent(
        correlationId: Long,
        timestamp: Long,
    ) = Unit

    override fun onNewLeadershipTermEvent(
        leadershipTermId: Long,
        logPosition: Long,
        timestamp: Long,
        termBaseLogPosition: Long,
        leaderMemberId: Int,
        logSessionId: Int,
        timeUnit: TimeUnit,
        appVersion: Int,
    ) {
        requireMillisecondClock(timeUnit)
    }

    private fun requireMillisecondClock(timeUnit: TimeUnit?) {
        if (timeUnit != TimeUnit.MILLISECONDS) fail(IllegalStateException("개발 거래 시각은 밀리초여야 합니다"))
    }

    override fun onRoleChange(newRole: Cluster.Role) = Unit

    override fun doBackgroundWork(nowNs: Long): Int {
        if (snapshotInProgress || !started) return 0
        val recovery = synchronized(recoveryCaptures) { recoveryCaptures.toList().also { recoveryCaptures.clear() } }
        if (recovery.isNotEmpty()) {
            try {
                val captured = state.recoveryState()
                recovery.forEach { it.complete(captured) }
            } catch (
                error: Throwable,
            ) {
                recovery.forEach { it.completeExceptionally(error) }
            }
        }
        val captures =
            synchronized(observationCaptures) {
                if (observationCaptures.isEmpty()) return recovery.size
                observationCaptures.toList().also { observationCaptures.clear() }
            }
        val waiting = captures.filterNot { it.isCancelled }
        if (waiting.isNotEmpty()) {
            val shared = CompletableFuture<FundingObservation?>()
            completeCapture(shared)
            shared.whenComplete { captured, error ->
                waiting.forEach { capture ->
                    if (error == null) capture.complete(captured) else capture.completeExceptionally(error)
                }
            }
        }
        return captures.size + recovery.size
    }

    override fun onTerminate(cluster: Cluster) {
        started = false
        rejectCaptures(IllegalStateException("개발 자금 서비스가 종료됐습니다"))
    }
}
