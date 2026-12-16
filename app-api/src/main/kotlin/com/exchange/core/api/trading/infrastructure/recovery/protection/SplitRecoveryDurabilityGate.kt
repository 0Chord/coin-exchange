package com.exchange.core.api.trading.infrastructure.recovery.protection

import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryVerdict
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ProjectionProtection
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.HttpOrderRecoveryGate
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.recovery.binding.splitBackupManifestSha256
import com.exchange.core.api.trading.infrastructure.recovery.gate.BoundedRecoveryDurabilityGate
import com.exchange.core.api.trading.infrastructure.recovery.gate.RecoveryDurabilityGate
import com.exchange.core.api.trading.infrastructure.recovery.gate.RecoveryMemberIdentity
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRecoveryAuthority
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryCut
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryFiles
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
    funds: SplitTradingNodeSettings,
    matching: SplitTradingNodeSettings,
    authorityEpoch: Long,
    authorityId: String,
    maxPending: Int,
    timeoutMs: Long,
    pollIntervalMs: Long,
    private val maxLagBytes: Long,
) : RecoveryDurabilityGate,
    ProjectionProtection,
    AutoCloseable {
    private val configuration = funds.configuration
    private val market =
        configuration.topology.fundsManifest.markets
            .single()
            .market.marketId.value
    private val fundsManifest = splitBackupManifestSha256(funds)
    private val matchingManifest = splitBackupManifestSha256(matching)
    private val authority =
        SplitRecoveryAuthority(
            market,
            authorityEpoch,
            authorityId,
            RecoveryMemberIdentity(configuration.fundsLineage, funds.clusterId, funds.transport.runId, fundsManifest),
            RecoveryMemberIdentity(configuration.matchingLineage, matching.clusterId, matching.transport.runId, matchingManifest),
        )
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
    override var cut: SplitRemoteRecoveryCut? = null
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
            synchronized(lock) {
                if (closed) return
                if (cut == next) {
                    lastFile = stamp
                    lastVerifiedAt = now
                    return
                }
                val certificate = authority.certify(next, lastAccepted)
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

    override fun projectionReady(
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

    override fun suspendOrders(reason: OrderQueryRecoveryFailure) {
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
