package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.FundsDispatchSource
import com.exchange.core.api.trading.infrastructure.aeron.delivery.MatchingResultSource
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQueryRecovery
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.common.MarketId
import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.ExclusivePublication
import io.aeron.Image
import io.aeron.cluster.codecs.CloseReason
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import io.aeron.cluster.service.ClusteredService
import io.aeron.logbuffer.Header
import org.agrona.DirectBuffer
import org.agrona.concurrent.AgentTerminationException
import org.agrona.concurrent.UnsafeBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 분리 실행의 확정 callback만 상태를 변경한다. 전송 작업에는 공개한 불변 매칭 결과만 공유한다. */
class SplitTradingClusterAdapter(
    val role: TradingServiceRole,
    targetConfiguration: SplitTradingConfiguration,
    private val onFatal: (Throwable) -> Unit = {},
    resultDeliveryEnabled: Boolean = false,
    private val onArchiveApplied: ((Long) -> Unit)? = null,
    fundsCapture: FundsArchiveCapture? = null,
    onMatchingArchiveResult: ((MatchingResultEnvelope) -> Unit)? = null,
    onDeliveryGeneration: (() -> Unit)? = null,
    resultCodec: SplitResultDeliveryCodec = SplitResultDeliveryCodec(targetConfiguration.genesisConfiguration.inputContractVersion),
) : ClusteredService,
    FundsDispatchSource,
    MatchingResultSource {
    internal val node =
        SplitTradingSession(
            role,
            targetConfiguration,
            resultDeliveryEnabled,
            fundsCapture,
            onMatchingArchiveResult,
        )
    private val replies = SplitClusterReplies(node, resultCodec)
    private val delivery = SplitDeliveryReads(node, onDeliveryGeneration)
    private val router = SplitCommandRouter(node, replies, delivery)
    private val snapshots = SplitRoleSnapshots(node)

    val started: Boolean get() = node.started
    val tradingReady: Boolean get() = node.tradingReady
    val activeConfigurationVersion: Long? get() = node.activeConfigurationVersion
    override val runtimeConfiguration: SplitTradingConfiguration get() = node.configuration
    override val preparedConfiguration: SplitTradingConfiguration? get() = node.preparedConfiguration
    val targetConfigurationReady: Boolean get() = node.targetConfigurationReady
    val failure: Throwable? get() = node.failure
    val lifecycle: TradingLifecycle get() = node.lifecycle
    val appliedLogPosition: Long get() = node.appliedLogPosition
    val malformedMessages: Long get() = node.malformedMessages

    /** 스냅샷 이후 재생이 끝나고 실제 리더가 될 때까지 세대를 공개하지 않는다. */
    override fun onStart(
        cluster: Cluster,
        snapshotImage: Image?,
    ) {
        check(!node.connected) { "종료한 분리 서비스를 다시 시작할 수 없습니다" }
        node.cluster = cluster
        node.serviceThread = Thread.currentThread()
        try {
            cluster.timeUnit()?.let(::requireMillisecondClock)
            node.appliedLogPosition = cluster.logPosition()
            if (snapshotImage != null) {
                node.snapshotInProgress = true
                try {
                    snapshots.restore(snapshotImage)
                } finally {
                    node.snapshotInProgress = false
                }
            }
            node.started = true
            node.refreshReadiness()
            onArchiveApplied?.invoke(node.appliedLogPosition)
        } catch (error: Throwable) {
            fail(error)
        }
    }

    override fun onSessionMessage(
        session: ClientSession?,
        timestamp: Long,
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
        header: Header,
    ) {
        applyMessage(session, timestamp, buffer, offset, length)
        onArchiveApplied?.invoke(appliedLogPosition)
        delivery.publishAppliedDispatch()
    }

    fun startArchiveReplay() {
        check(node.fundsArchiveFacts != null || node.onMatchingArchiveResult != null)
        check(!node.directDispatchReads && !node.started && node.failure == null && !node.connected)
        node.serviceThread = Thread.currentThread()
        node.started = true
        node.refreshReadiness()
    }

    fun archiveRecoveryState(offset: Int): OrderQueryRecovery {
        check(node.started && !node.connected)
        return checkNotNull(router.queries.recoveryState(offset)) { "Archive 복구 계정 위치가 올바르지 않습니다" }
    }

    fun archiveRetiredThrough(marketId: MarketId): Long {
        check(node.started && !node.connected)
        return if (node.role == TradingServiceRole.FUNDS) {
            val stream = node.configuration.dispatchConfiguration.stream(marketId)
            checkNotNull(node.funds).pendingDispatch(stream, 1, 1, 1).matchingAppliedThrough
        } else {
            val stream = node.configuration.matchingConfiguration.resultStream(marketId)
            checkNotNull(node.matching).readResults(stream, 1, 1, 1).fundsSettledThrough
        }
    }

    fun replayArchiveInput(frame: RecordedApplicationFrame) {
        check(!node.connected && frame.position > node.appliedLogPosition)
        applyMessage(null, frame.timestamp, UnsafeBuffer(frame.bytes), 0, frame.bytes.size, frame.position)
    }

    private fun applyMessage(
        session: ClientSession?,
        timestamp: Long,
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
        replayPosition: Long? = null,
    ) {
        node.ensureRunning()
        try {
            node.appliedLogPosition =
                if (replayPosition == null) {
                    requireMillisecondClock(node.cluster.timeUnit())
                    node.cluster.logPosition()
                } else {
                    replayPosition
                }
            router.handle(session, timestamp, buffer, offset, length)
        } catch (error: Throwable) {
            fail(error)
        }
    }

    override fun activeGeneration(): Long? = delivery.activeGeneration()

    override fun activeResultGeneration(): Long? = delivery.activeResultGeneration()

    override fun hasResultAt(
        generation: Long,
        stream: MatchingResultStream,
        fromSequence: Long,
    ): Boolean = delivery.hasResultAt(generation, stream, fromSequence)

    override fun expirationDeadline(generation: Long): Long? = delivery.expirationDeadline(generation)

    override fun readDispatch(
        generation: Long,
        stream: FundsDispatchStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): CompletableFuture<FundsDispatchRead> = delivery.readDispatch(generation, stream, fromSequence, maxEntries, maxBytes)

    override fun readResults(
        generation: Long,
        stream: MatchingResultStream,
        fromSequence: Long,
        maxEntries: Int,
        maxBytes: Long,
    ): CompletableFuture<MatchingResultRead> = delivery.readResults(generation, stream, fromSequence, maxEntries, maxBytes)

    override fun doBackgroundWork(nowNs: Long): Int = delivery.doBackgroundWork()

    override fun onTakeSnapshot(snapshotPublication: ExclusivePublication) {
        node.ensureRunning()
        try {
            check(node.tradingReady && node.lifecycle == TradingLifecycle.RUNNING) { "초기화 전 분리 역할은 Snapshot을 만들 수 없습니다" }
            node.snapshotInProgress = true
            delivery.invalidateGeneration("Snapshot 처리로 전달 조회 세대가 만료됐습니다")
            snapshots.save(snapshotPublication)
        } catch (error: Throwable) {
            fail(error)
        } finally {
            node.snapshotInProgress = false
            delivery.refreshGeneration()
        }
    }

    override fun onRoleChange(newRole: Cluster.Role) {
        node.liveLeader = newRole == Cluster.Role.LEADER
        delivery.invalidateGeneration("역할 변경으로 전달 조회 세대가 만료됐습니다")
        delivery.refreshGeneration()
    }

    private fun requireMillisecondClock(unit: TimeUnit?) {
        check(unit == TimeUnit.MILLISECONDS) { "개발 거래 시각은 밀리초여야 합니다" }
    }

    private fun fail(error: Throwable): Nothing {
        node.failure = error
        node.started = false
        node.tradingReady = false
        node.liveLeader = false
        delivery.invalidateGeneration("분리 역할 서비스가 실패했습니다")
        try {
            onFatal(error)
        } catch (notificationFailure: Throwable) {
            if (notificationFailure !== error) error.addSuppressed(notificationFailure)
        }
        throw AgentTerminationException("분리 역할 서비스가 실패했습니다", error)
    }

    override fun onTerminate(cluster: Cluster) {
        node.started = false
        node.tradingReady = false
        node.liveLeader = false
        delivery.invalidateGeneration("분리 역할 서비스가 종료됐습니다")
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
        try {
            requireMillisecondClock(timeUnit)
        } catch (error: Throwable) {
            fail(error)
        }
    }
}
