package com.exchange.core.api.trading.infrastructure.aeron.feed.archive

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.balance.BalanceQueryCode
import com.exchange.core.api.trading.application.model.balance.BalanceSourceStatus
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.ArchivePositionRegressedException
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.application.port.OrderQueryWriteConflictException
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveContinuityException
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.feed.ProjectionBlockWriter
import com.exchange.core.api.trading.infrastructure.aeron.feed.QueryMarketActivation
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryCut
import com.exchange.core.trading.request.topology.ClusterLineage
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/** 확정 로그를 독립 상태에 재생한다. 저장 확인은 이 작업의 진행에만 쓰인다. */
class ArchiveOrderQueryFeedWorker(
    private val store: OrderQueryFeedStore,
    namespace: OrderQueryNamespace,
    private val consumerId: String,
    private val configuration: SplitTradingConfiguration,
    private val fundsSource: SplitArchiveSource,
    matchingSources: Map<ClusterLineage, SplitArchiveSource>,
    applyBalances: (() -> Boolean)? = null,
    private val protection: ProjectionProtection? = null,
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val blockWriter = ProjectionBlockWriter(store, running)
    private val logger = LoggerFactory.getLogger(javaClass)
    private val thread: Thread
    private val projection =
        ArchiveProjectionCursor(configuration, fundsSource, matchingSources, protection != null, ::checkRunning, logger)
    private val writer = ArchiveProjectionWriter(store, projection, ::checkRunning, configuration, consumerId)
    private val verifier = ArchiveCatchUpVerifier(store, projection, protection, ::checkRunning)
    private val balances = ArchiveBalanceProjector(applyBalances, protection, ::checkRunning, logger)
    val balanceStatus: BalanceSourceStatus get() = balances.balanceStatus
    private var initialized = false
    private var verified = false
    private var rewindRequired = false

    @Volatile
    var verifiedConfigurationVersion: Long? = null
        private set

    @Volatile
    var configurationVerificationFailed = false
        private set

    init {
        require(configuration.archiveQueryEnabled && namespace.fundsLineage == configuration.fundsLineage)
        require(namespace.markets == projection.contexts.keys)
        require(
            matchingSources.keys ==
                projection.streams.values
                    .map { it.matchingLineage }
                    .toSet(),
        )
        require(protection == null || projection.contexts.size == 1) { "외부 복원 보호는 단일 마켓에서만 지원합니다" }
        thread =
            Thread(::run, "order-query-archive").apply {
                isDaemon = true
                start()
            }
    }

    private fun run() {
        try {
            projectUntilClosed()
        } finally {
            protection?.suspendOrders(OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE)
            if (balanceStatus.error != BalanceQueryCode.QUERY_INCONSISTENT) balances.balanceStatus = BalanceSourceStatus()
            verifiedConfigurationVersion = null
            for (source in listOf(fundsSource) + projection.matchingArchives.values.map { it.source }) {
                runCatching(source::close).onFailure { logger.warn("Archive 조회 원본을 닫지 못했습니다", it) }
            }
        }
    }

    private fun projectUntilClosed() {
        while (running.get()) {
            try {
                if (!initialized) initialize()
                projectPage()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (failure: Exception) {
                if (!running.get() || !retry(failure)) break
            }
        }
    }

    private fun initialize() {
        store.initialize(
            consumerId,
            projection.streams,
            projection.contexts,
            configuration.topologySha256,
            settlementEnabled = true,
            activation = QueryMarketActivation.from(configuration),
        )
        checkRunning()
        store.suspendProjection()
        initialized = true
    }

    private fun projectPage() {
        checkRunning()
        val cut = protection?.cut
        if (protection != null && cut == null) {
            if (verified) store.suspendProjection()
            balances.balanceStatus = BalanceSourceStatus()
            verified = false
            verifiedConfigurationVersion = null
            Thread.sleep(20)
            return
        }
        val progress = store.progress()
        if (progress.lifecycle == OrderQueryLifecycle.BLOCKED) {
            throw OrderQueryInconsistentException("조회 DB가 이미 차단됐습니다")
        }
        if (verified && progress.lifecycle == OrderQueryLifecycle.INITIALIZING) {
            verified = false
            verifiedConfigurationVersion = null
            balances.balanceStatus = BalanceSourceStatus()
            protection?.suspendOrders(OrderQueryRecoveryFailure.DB_UNAVAILABLE)
        }
        val durable = writer.savedSequences(progress)
        verifier.requireWithinCut(cut, durable)
        if (rewindRequired || durable.wentBackFrom(writer.saved)) {
            checkRunning()
            balances.balanceStatus = BalanceSourceStatus()
            protection?.suspendOrders(OrderQueryRecoveryFailure.DB_UNAVAILABLE)
            store.suspendProjection()
            rewind()
            rewindRequired = false
            verified = false
        }
        writer.saved = durable
        val advanced = collect(cut)
        if (!verified) {
            verified = verifier.verify(cut, writer.saved)
            if (verified) verifiedConfigurationVersion = projection.targetVersion
        }
        val balancesAdvanced = balances.projectBalances()
        if (verified && !balances.hasError && !balancesAdvanced) {
            protection?.projectionReady(projection.fundsRead, projection.protectedArchive.read, projection.ledgerThrough)
        }
        if (!advanced && !balancesAdvanced) Thread.sleep(20)
    }

    private fun collect(cut: SplitRemoteRecoveryCut?): Boolean {
        val previousFunds = projection.fundsRead.position
        projection.readFunds(cut, balances)
        writer.writeFunding()
        val advanced = projection.readMatching(cut)
        writer.writeMatchingAndSettlements()
        return previousFunds != projection.fundsRead.position || advanced
    }

    private fun rewind() {
        projection.rewind()
        verifiedConfigurationVersion = null
        balances.reset()
    }

    private fun retry(failure: Exception): Boolean {
        verifiedConfigurationVersion = null
        balances.balanceStatus = BalanceSourceStatus(error = BalanceQueryCode.QUERY_UNAVAILABLE)
        protection?.suspendOrders(OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE)
        if (failure is ArchivePositionRegressedException) {
            rewindRequired = true
            return true
        }
        val brokenActivationHistory = configuration.previousConfiguration != null && failure is SplitArchiveContinuityException
        if (brokenActivationHistory || failure is IllegalArgumentException || failure is OrderQueryWriteConflictException ||
            failure is OrderQueryInconsistentException || failure is OrderQueryLedgerException
        ) {
            val alreadyBlocked = runCatching { store.progress().lifecycle == OrderQueryLifecycle.BLOCKED }.getOrDefault(false)
            if (!running.get()) return false
            configurationVerificationFailed = true
            balances.balanceStatus = BalanceSourceStatus(error = BalanceQueryCode.QUERY_INCONSISTENT)
            logger.error("Archive 조회 반영을 중단합니다", failure)
            if (!alreadyBlocked && (initialized || configuration.previousConfiguration == null)) {
                blockWriter.persist(failure.message ?: "Archive 조회 원본 불일치")
            }
            return false
        }
        if (verified) runCatching { store.suspendProjection() }
        verified = false
        logger.warn("Archive 조회 반영을 다시 시도합니다: {}", failure.message)
        try {
            Thread.sleep(250)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return true
    }

    private fun checkRunning() {
        if (!running.get()) throw InterruptedException()
    }

    override fun close() {
        running.set(false)
        thread.interrupt()
        thread.join(10_000)
        check(!thread.isAlive) { "Archive 조회 작업을 종료하지 못했습니다" }
    }
}
