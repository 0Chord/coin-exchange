package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.api.trading.application.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.OrderQueryRecoveryVerdict
import com.exchange.core.api.trading.infrastructure.aeron.HttpOrderRecoveryGate
import com.exchange.core.api.trading.infrastructure.aeron.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.SplitTradingNodeSettings
import com.exchange.core.trading.request.topology.ClusterLineage
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** WAS는 별도 저장 영역이 발행한 복원 위치를 읽고, 그 범위의 조회 대사 뒤에 주문을 받는다. */
internal class SplitRecoveryDurabilityGate(
    private val root: Path,
    private val funds: SplitTradingNodeSettings,
    private val matching: SplitTradingNodeSettings,
    private val authorityEpoch: Long,
    private val authorityId: String,
    maxPending: Int,
    timeoutMs: Long,
    pollIntervalMs: Long,
    private val maxLagBytes: Long,
) : RecoveryDurabilityGate,
    AutoCloseable {
    private val configuration = funds.configuration
    private val market =
        configuration.topology.fundsManifest.markets
            .single()
            .market.marketId.value
    private val fundsManifest = splitBackupManifestSha256(funds)
    private val matchingManifest = splitBackupManifestSha256(matching)
    private val waiters =
        BoundedRecoveryDurabilityGate(configuration.fundsLineage, authorityEpoch, fundsManifest, maxPending, timeoutMs)
    private val reader =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "split-recovery-reader").apply { isDaemon = true }
        }
    private val lock = Any()
    private val logger = LoggerFactory.getLogger(javaClass)
    private var lastReadFailure: String? = null
    private var lastAccepted: SplitRemoteRecoveryCut? = null
    private var lastFile: ProofFile? = null
    private var lastVerifiedAt = 0L
    private var closed = false
    val orderGate = HttpOrderRecoveryGate(protectTokenChanges = true)

    private data class ProofFile(
        val key: Any,
        val size: Long,
        val modifiedAt: FileTime,
    )

    @Volatile
    var cut: SplitRemoteRecoveryCut? = null
        private set

    init {
        require(root.isAbsolute && root.normalize() == root)
        require(pollIntervalMs > 0 && maxLagBytes > 0)
        reader.scheduleWithFixedDelay(::refresh, 0, pollIntervalMs, TimeUnit.MILLISECONDS)
    }

    private fun refresh() {
        try {
            val path = root.resolve(SplitRemoteRecoveryFiles.FILE_NAME)
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            require(attributes.isRegularFile)
            val stamp = attributes.fileKey()?.let { key -> ProofFile(key, attributes.size(), attributes.lastModifiedTime()) }
            val now = System.nanoTime()
            if (stamp != null && lastFile == stamp && cut != null && now - lastVerifiedAt < TimeUnit.MILLISECONDS.toNanos(250)) return
            val next = SplitRemoteRecoveryFiles.read(root)
            require(next.authorityEpoch == authorityEpoch && next.authorityId == authorityId && next.market == market) {
                "외부 복구 위치의 권한 또는 세대가 다릅니다"
            }
            require(next.fundsRunId == funds.transport.runId && next.matchingRunId == matching.transport.runId) {
                "외부 복구 위치의 거래 실행 ID가 다릅니다"
            }
            require(
                next.funds.lineage == configuration.fundsLineage && next.funds.clusterId == funds.clusterId &&
                    next.funds.executionManifestSha256 == fundsManifest,
            )
            require(
                next.matching.lineage == configuration.matchingLineage && next.matching.clusterId == matching.clusterId &&
                    next.matching.executionManifestSha256 == matchingManifest,
            )
            synchronized(lock) {
                if (closed) return
                if (cut == next) {
                    lastFile = stamp
                    lastVerifiedAt = now
                    return
                }
                val previous = lastAccepted
                if (previous != null) {
                    require(next.fundsOrigin == previous.fundsOrigin && next.matchingOrigin == previous.matchingOrigin) {
                        "양쪽 외부 Archive의 시작 기록이 바뀌었습니다"
                    }
                    require(
                        next.funds.recoverableThrough >= previous.funds.recoverableThrough &&
                            next.matching.recoverableThrough >= previous.matching.recoverableThrough &&
                            next.funds.appliedThrough >= previous.funds.appliedThrough &&
                            next.matching.appliedThrough >= previous.matching.appliedThrough,
                    ) { "외부 복구 위치가 후퇴했습니다" }
                    val sameFundsProof = next.funds.recoverableThrough != previous.funds.recoverableThrough || next.funds == previous.funds
                    val sameMatchingProof =
                        next.matching.recoverableThrough != previous.matching.recoverableThrough || next.matching == previous.matching
                    require(sameFundsProof && sameMatchingProof) { "같은 외부 복구 위치의 증명이 달라졌습니다" }
                }
                val certificate =
                    RemoteRecoveryCertificate(
                        lineage = next.funds.lineage,
                        authorityEpoch = next.authorityEpoch,
                        recoverableThrough = next.funds.appliedThrough,
                        recoveryManifestSha256 = RemoteRecoveryFiles.sha256(next.encode()),
                        executionManifestSha256 = fundsManifest,
                    )
                waiters.acceptCertificate(certificate)
                lastAccepted = next
                lastReadFailure = null
                lastFile = stamp
                lastVerifiedAt = now
                cut = next
                if (!next.admissionsOpen) suspendOrders(OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE)
            }
        } catch (failure: Exception) {
            val reason = failure.message ?: failure.javaClass.simpleName
            if (lastReadFailure != reason) {
                logger.warn("외부 복구 위치 확인 대기: {}", reason)
                lastReadFailure = reason
            }
            synchronized(lock) {
                if (closed) return
                cut = null
                lastFile = null
                suspendOrders(OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE)
            }
        }
    }

    fun projectionReady(
        fundsRead: SplitArchiveRead,
        matchingRead: SplitArchiveRead,
        ledgerThrough: Long,
    ) {
        synchronized(lock) {
            if (closed) return
            val protected = cut ?: return
            val term = fundsRead.leadershipTermId ?: return
            if (!protected.admissionsOpen || fundsRead.livePosition - protected.funds.appliedThrough > maxLagBytes ||
                matchingRead.livePosition - protected.matching.appliedThrough > maxLagBytes
            ) {
                suspendOrders(OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE)
                return
            }
            if (!orderGate.current.isReadyFor(term)) {
                orderGate.publish(
                    OrderQueryRecoveryVerdict(
                        OrderQueryRecoveryStatus.READY,
                        logPosition = fundsRead.position,
                        ledgerThrough = ledgerThrough,
                    ),
                    term,
                )
            }
        }
    }

    fun suspendOrders(reason: OrderQueryRecoveryFailure) {
        if (orderGate.current.verdict.reason == reason) return
        orderGate.publish(OrderQueryRecoveryVerdict(OrderQueryRecoveryStatus.BLOCKED, reason))
    }

    override fun awaitProtected(
        lineage: ClusterLineage,
        position: Long,
    ): CompletionStage<Unit> =
        synchronized(lock) {
            if (cut == null) {
                CompletableFuture.failedFuture(IllegalStateException("검증된 외부 복구 위치가 없습니다"))
            } else {
                waiters.awaitProtected(lineage, position)
            }
        }

    override fun close() {
        synchronized(lock) {
            closed = true
            cut = null
            orderGate.close()
        }
        reader.shutdownNow()
        waiters.close()
    }
}
