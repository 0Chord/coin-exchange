package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.application.BalanceArchiveObservation
import com.exchange.core.api.trading.application.BalanceQueryCode
import com.exchange.core.api.trading.application.BalanceSourceStatus
import com.exchange.core.api.trading.application.OrderQueryLifecycle
import com.exchange.core.api.trading.application.OrderQueryNamespace
import com.exchange.core.api.trading.application.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.port.MAX_LEDGER_PAGE_ENTRIES
import com.exchange.core.api.trading.application.port.MAX_SETTLEMENT_PAGE_ENTRIES
import com.exchange.core.api.trading.application.port.MAX_SOURCE_PAGE_BYTES
import com.exchange.core.api.trading.application.port.MAX_SOURCE_PAGE_ENTRIES
import com.exchange.core.api.trading.application.port.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.application.port.OrderQuerySourceBounds
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import com.exchange.core.api.trading.application.port.OrderQueryWriteConflictException
import com.exchange.core.api.trading.infrastructure.codec.OrderQueryRecoveryOrder
import com.exchange.core.api.trading.infrastructure.codec.OrderQuerySourceCodec
import com.exchange.core.api.trading.infrastructure.recovery.SplitRecoveryDurabilityGate
import com.exchange.core.api.trading.infrastructure.recovery.SplitRemoteRecoveryCut
import com.exchange.core.api.trading.infrastructure.recovery.splitRecoveryOrigin
import com.exchange.core.ledger.Balance
import com.exchange.core.ledger.LedgerReconciliationScope
import com.exchange.core.ledger.ReconciliationStatus
import com.exchange.core.ledger.ReservationHold
import com.exchange.core.trading.ClusterLineage
import com.exchange.core.trading.FundsLedgerBatch
import com.exchange.core.trading.FundsLedgerRecovery
import com.exchange.core.trading.FundsOrderDispatch
import com.exchange.core.trading.MatchingFundsSettledAck
import com.exchange.core.trading.MatchingResultEnvelope
import com.exchange.core.trading.SettlementFact
import com.exchange.core.trading.TradingMarketContext
import com.exchange.core.trading.TradingServiceRole
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.TransactionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 확정 로그를 독립 상태에 재생한다. 저장 확인은 이 작업의 진행에만 쓰인다. */
internal class ArchiveOrderQueryFeedWorker(
    private val store: OrderQueryFeedStore,
    namespace: OrderQueryNamespace,
    private val consumerId: String,
    private val configuration: SplitTradingConfiguration,
    private val fundsSource: SplitArchiveSource,
    matchingSources: Map<ClusterLineage, SplitArchiveSource>,
    private val applyBalances: ((TradingMarketContext) -> Boolean)? = null,
    private val protection: SplitRecoveryDurabilityGate? = null,
) : AutoCloseable {
    private val context =
        configuration.topology.fundsManifest.markets
            .single()
    private val market = context.market.marketId.value
    private val stream = configuration.matchingConfiguration.resultStream(context.market.marketId)
    private val matchingSource = matchingSources.getValue(stream.matchingLineage)
    private var funds = SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureRecoveryFacts = protection != null)
    private var matching = SplitArchiveProjection(TradingServiceRole.MATCHING, configuration)
    private val codec = OrderQuerySourceCodec(configuration.inputContractVersion)
    private val running = AtomicBoolean(true)
    private val logger = LoggerFactory.getLogger(javaClass)
    private val thread: Thread

    @Volatile
    var balanceStatus = BalanceSourceStatus()
        private set

    private var balanceProjectionError: BalanceQueryCode? = null
    private var fundsRead = SplitArchiveRead(0, false)
    private var matchingRead = SplitArchiveRead(0, false)
    private var admitted = 0L
    private var matched = 0L
    private var settled = 0L
    private var ledgerThrough = 0L
    private var waitingForKafkaLedger = false
    private var fundsOrigin: String? = null
    private var matchingOrigin: String? = null
    private val admissions = ArrayDeque<FundsOrderDispatch>()
    private val matches = ArrayDeque<MatchingResultEnvelope>()
    private val settlements = ArrayDeque<ArchiveSettlement>()
    private val ledger = ArrayDeque<FundsLedgerBatch>()
    private var saved = SavedSequences(0L, 0L, 0L, 0L, 0L)

    private data class SavedSequences(
        val admissions: Long,
        val matches: Long,
        val settlements: Long,
        val financial: Long,
        val ledger: Long,
    ) {
        fun wentBackFrom(previous: SavedSequences): Boolean =
            admissions < previous.admissions || matches < previous.matches || settlements < previous.settlements ||
                financial < previous.financial || ledger < previous.ledger
    }

    init {
        require(configuration.archiveQueryEnabled && namespace.fundsLineage == configuration.fundsLineage)
        require(namespace.markets == setOf(market) && matchingSources.keys == setOf(stream.matchingLineage))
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
            if (balanceStatus.error != BalanceQueryCode.QUERY_INCONSISTENT) balanceStatus = BalanceSourceStatus()
            for (source in listOf(fundsSource, matchingSource)) {
                runCatching(source::close).onFailure { logger.warn("Archive 조회 원본을 닫지 못했습니다", it) }
            }
        }
    }

    private fun projectUntilClosed() {
        var initialized = false
        var verified = false
        while (running.get()) {
            try {
                if (!initialized) {
                    store.initialize(
                        consumerId,
                        mapOf(market to stream),
                        mapOf(market to context),
                        configuration.topologySha256,
                        settlementEnabled = true,
                    )
                    checkRunning()
                    store.suspendProjection()
                    initialized = true
                }
                checkRunning()
                val cut = protection?.cut
                if (protection != null && cut == null) {
                    if (verified) store.suspendProjection()
                    balanceStatus = BalanceSourceStatus()
                    verified = false
                    Thread.sleep(20)
                    continue
                }
                val progress = store.progress()
                val durable = savedSequences(progress)
                if (cut != null) {
                    val protected = cut.progress
                    require(
                        durable.admissions <= protected.admissions && durable.matches <= protected.results &&
                            durable.settlements <= protected.settlements && durable.financial <= protected.settlements &&
                            durable.ledger <= protected.ledger,
                    ) { "PostgreSQL 조회 기록이 외부 복원 범위보다 앞섭니다" }
                }
                if (durable.wentBackFrom(saved)) {
                    checkRunning()
                    balanceStatus = BalanceSourceStatus()
                    protection?.suspendOrders(OrderQueryRecoveryFailure.DB_UNAVAILABLE)
                    store.suspendProjection()
                    rewind()
                    verified = false
                }
                saved = durable
                val advanced = collect(cut)
                val archiveCaughtUp = fundsRead.caughtUp && matchingRead.caughtUp && funds.isReady && matching.isReady
                val queryCaughtUp = archiveCaughtUp && admissions.isEmpty() && matches.isEmpty()
                val financeMayLag = protection == null && waitingForKafkaLedger
                if (!verified && queryCaughtUp && ((ledger.isEmpty() && settlements.isEmpty()) || financeMayLag)) {
                    val ordersSettled = protection == null || protectedOrdersSettled()
                    if (cut != null) {
                        val protected = cut.progress
                        require(
                            admitted == protected.admissions && matched == protected.results && settled == protected.settlements &&
                                ledgerThrough == protected.ledger,
                        ) { "Archive의 업무 진행 위치와 외부 복원 범위가 다릅니다" }
                    }
                    verified = ordersSettled && verifyCatchUp(financeMayLag)
                }
                val balancesAdvanced = projectBalances()
                if (verified && balanceProjectionError == null && !balancesAdvanced) {
                    protection?.projectionReady(fundsRead, matchingRead, ledgerThrough)
                }
                if (!advanced && !balancesAdvanced) Thread.sleep(20)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (failure: Exception) {
                if (!running.get()) break
                balanceStatus = BalanceSourceStatus(error = BalanceQueryCode.QUERY_UNAVAILABLE)
                protection?.suspendOrders(OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE)
                if (failure is IllegalArgumentException || failure is OrderQueryWriteConflictException ||
                    failure is OrderQueryInconsistentException || failure is OrderQueryLedgerException
                ) {
                    // 진행 위치를 읽은 직후 DB가 복원됐다면, 다음 쓰기에서 순번 공백이 먼저 보일 수 있다.
                    val restored = runCatching { savedSequences(store.progress()) }.getOrNull()
                    if (!running.get()) break
                    if (restored != null && restored.wentBackFrom(saved)) {
                        runCatching { store.suspendProjection() }
                        rewind()
                        saved = restored
                        verified = false
                        continue
                    }
                    balanceStatus = BalanceSourceStatus(error = BalanceQueryCode.QUERY_INCONSISTENT)
                    runCatching { store.block(failure.message ?: "Archive 조회 원본 불일치") }
                    logger.error("Archive 조회 반영을 중단합니다", failure)
                    break
                }
                if (verified) runCatching { store.suspendProjection() }
                verified = false
                logger.warn("Archive 조회 반영을 다시 시도합니다: {}", failure.message)
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    private fun collect(cut: SplitRemoteRecoveryCut?): Boolean {
        val previousFunds = fundsRead.position
        val previousMatching = matchingRead.position
        // Kafka를 기다리는 중에도 주문을 읽되, 대기 분개가 기존 원장 한도에 닿으면 추가 읽기를 쉰다.
        val canReadWhileKafkaLags =
            waitingForKafkaLedger && ledger.size < FundsLedgerRecovery.MAX_RETAINED_ENTRIES &&
                ledger.sumOf { it.canonicalBytes } < FundsLedgerRecovery.MAX_RETAINED_BYTES &&
                settlements.size < FundsLedgerRecovery.MAX_RETAINED_ENTRIES
        if (admissions.isEmpty() && ((ledger.isEmpty() && settlements.isEmpty()) || canReadWhileKafkaLags)) {
            checkRunning()
            fundsRead =
                read(fundsSource, previousFunds, cut?.funds?.appliedThrough) { frame ->
                    if (cut != null && fundsOrigin == null) {
                        fundsOrigin = splitRecoveryOrigin(frame)
                        require(cut.fundsOrigin == fundsOrigin) { "자금 Archive와 외부 사본의 시작 기록이 다릅니다" }
                    }
                    val facts = funds.apply(frame)
                    admissions.addAll(facts.admissions)
                    ledger.addAll(facts.ledger)
                    facts.admissions.lastOrNull()?.let { admitted = it.admissionSequence }
                    facts.ledger.lastOrNull()?.let { ledgerThrough = it.sequence }
                    settlements.addAll(facts.settlements)
                    facts.settlements.lastOrNull()?.let { settled = it.fact.resultSequence }
                }
            if (applyBalances != null) {
                balanceStatus =
                    balanceStatus.copy(
                        observation =
                            BalanceArchiveObservation(
                                ledgerThrough = ledgerThrough,
                                caughtUp = fundsRead.caughtUp,
                                expiresAtNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SPLIT_ARCHIVE_READ_TIMEOUT_MS),
                            ),
                        error = balanceProjectionError,
                    )
            }
        }
        while (admissions.isNotEmpty()) {
            checkRunning()
            val page = sourcePage(admissions, encode = { codec.admissionBytes(0, it) })
            if (page.size == 1) {
                val (fact, payload) = page.single()
                store.applyAdmission(fact, payload)
            } else {
                store.applyAdmissionPage(page)
            }
            saved = saved.copy(admissions = maxOf(saved.admissions, page.last().first.admissionSequence))
            repeat(page.size) { admissions.removeFirst() }
        }
        while (ledger.isNotEmpty()) {
            checkRunning()
            val page = ArrayList<FundsLedgerBatch>(MAX_LEDGER_PAGE_ENTRIES)
            var remainingBytes = FundsLedgerRecovery.MAX_RETAINED_BYTES
            for (batch in ledger) {
                if (page.size == MAX_LEDGER_PAGE_ENTRIES || batch.canonicalBytes > remainingBytes) break
                page.add(batch)
                remainingBytes -= batch.canonicalBytes
            }
            require(page.isNotEmpty()) { "Archive 원장 분개가 DB 쓰기 한도를 초과했습니다" }
            val through = store.applyArchiveLedgerPage(page)
            saved = saved.copy(ledger = maxOf(saved.ledger, through))
            while (ledger.isNotEmpty() && ledger.first().sequence <= through) ledger.removeFirst()
            waitingForKafkaLedger = through < page.last().sequence
            if (waitingForKafkaLedger) break
        }

        if (matches.isEmpty()) {
            checkRunning()
            matchingRead =
                read(matchingSource, previousMatching, cut?.matching?.appliedThrough) { frame ->
                    if (cut != null && matchingOrigin == null) {
                        matchingOrigin = splitRecoveryOrigin(frame)
                        require(cut.matchingOrigin == matchingOrigin) { "매칭 Archive와 외부 사본의 시작 기록이 다릅니다" }
                    }
                    val facts = matching.apply(frame)
                    matches.addAll(facts.matching)
                    facts.matching.lastOrNull()?.let { matched = it.resultSequence }
                }
        }
        while (matches.isNotEmpty()) {
            checkRunning()
            val page =
                sourcePage(matches, encode = { codec.resultBytes(0, it) }) { fact ->
                    fact.input.admissionSequence <= saved.admissions &&
                        fact.effects.all { it.origin.admissionSequence <= saved.admissions }
                }
            if (page.isEmpty()) break
            if (page.size == 1) {
                val (fact, payload) = page.single()
                store.applyMatching(fact, payload)
            } else {
                store.applyMatchingPage(page)
            }
            saved = saved.copy(matches = maxOf(saved.matches, page.last().first.resultSequence))
            repeat(page.size) { matches.removeFirst() }
        }

        val confirmedLedgerThrough = ledger.firstOrNull()?.sequence?.minus(1) ?: ledgerThrough
        while (settlements.isNotEmpty()) {
            val page = ArrayList<SettlementFact>(MAX_SETTLEMENT_PAGE_ENTRIES)
            var remainingBytes = SettlementFact.MAX_CANONICAL_BYTES
            for (pending in settlements) {
                val fact = pending.fact
                if (fact.resultSequence > saved.matches || pending.ledgerThrough > confirmedLedgerThrough ||
                    page.size == MAX_SETTLEMENT_PAGE_ENTRIES || fact.canonicalBytes > remainingBytes
                ) {
                    break
                }
                page.add(fact)
                remainingBytes -= fact.canonicalBytes
            }
            if (page.isEmpty()) break

            checkRunning()
            val last = page.last().resultSequence
            val stored = if (page.size == 1) store.applySettlement(page.first()) else store.applySettlementPage(page)
            check(stored == last)
            saved = saved.copy(settlements = maxOf(saved.settlements, stored))

            // 원장과 정산 분개가 커밋된 뒤 금융 완료를 반영한다.
            checkRunning()
            val watermark = MatchingFundsSettledAck(stream, last, context)
            if (page.size == 1) store.applyFinancial(watermark) else store.applyFinancialPage(page.first().resultSequence, watermark)
            saved = saved.copy(financial = maxOf(saved.financial, last))
            repeat(page.size) { settlements.removeFirst() }
        }
        return previousFunds != fundsRead.position || previousMatching != matchingRead.position
    }

    private fun <T> sourcePage(
        facts: ArrayDeque<T>,
        encode: (T) -> ByteArray,
        canApply: (T) -> Boolean = { true },
    ): List<Pair<T, ByteArray>> {
        val page = ArrayList<Pair<T, ByteArray>>(MAX_SOURCE_PAGE_ENTRIES)
        var remainingBytes = MAX_SOURCE_PAGE_BYTES
        for (fact in facts) {
            if (page.size == MAX_SOURCE_PAGE_ENTRIES || !canApply(fact)) break
            val payload = encode(fact)
            if (page.isNotEmpty() && payload.size > remainingBytes) break
            page.add(fact to payload)
            remainingBytes -= payload.size
        }
        return page
    }

    private fun read(
        source: SplitArchiveSource,
        previous: Long,
        protectedThrough: Long?,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead =
        if (protectedThrough == null) source.read(previous, consume) else source.readThrough(previous, protectedThrough, consume)

    private fun projectBalances(): Boolean {
        val applyPage = applyBalances ?: return false
        if (balanceProjectionError == BalanceQueryCode.QUERY_INCONSISTENT) return false
        checkRunning()
        return try {
            val advanced = applyPage(context)
            if (balanceProjectionError != null) {
                balanceProjectionError = null
                balanceStatus = balanceStatus.copy(error = null)
            }
            advanced
        } catch (failure: RuntimeException) {
            val code =
                when (failure) {
                    is OrderQueryInconsistentException, is OrderQueryLedgerException, is DataIntegrityViolationException -> {
                        BalanceQueryCode.QUERY_INCONSISTENT
                    }

                    is DataAccessException, is TransactionException, is OrderQueryUnavailableException -> {
                        BalanceQueryCode.QUERY_UNAVAILABLE
                    }

                    else -> {
                        throw failure
                    }
                }
            protection?.suspendOrders(OrderQueryRecoveryFailure.DB_UNAVAILABLE)
            if (balanceProjectionError != code) logger.warn("PostgreSQL 잔고 반영 실패", failure)
            balanceProjectionError = code
            balanceStatus = balanceStatus.copy(error = code, session = Any())
            false
        }
    }

    private fun savedSequences(progress: OrderQueryFeedProgress): SavedSequences {
        checkRunning()
        return SavedSequences(
            progress.admissionThrough,
            progress.matchingThrough.getValue(market),
            progress.settlementThrough.getValue(market),
            progress.financialThrough.getValue(market),
            store.ledgerThrough(),
        )
    }

    private fun rewind() {
        // DB 백업의 순번이 뒤로 이동하면 남아 있는 로그 처음부터 원문과 커밋 순번을 다시 대조한다.
        funds = SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureRecoveryFacts = protection != null)
        matching = SplitArchiveProjection(TradingServiceRole.MATCHING, configuration)
        fundsRead = SplitArchiveRead(0, false)
        matchingRead = SplitArchiveRead(0, false)
        admitted = 0
        matched = 0
        settled = 0
        ledgerThrough = 0
        waitingForKafkaLedger = false
        fundsOrigin = null
        matchingOrigin = null
        balanceProjectionError = null
        admissions.clear()
        matches.clear()
        settlements.clear()
        ledger.clear()
    }

    private fun verifyCatchUp(financeMayLag: Boolean): Boolean {
        checkRunning()
        val progress = store.progress()
        require(progress.lifecycle != OrderQueryLifecycle.BLOCKED)
        val storedMatching = progress.matchingThrough.getValue(market)
        val storedSettlement = progress.settlementThrough.getValue(market)
        val storedFinancial = progress.financialThrough.getValue(market)
        checkRunning()
        val storedLedger = store.ledgerThrough()
        if (progress.admissionThrough > admitted || storedMatching > matched || storedSettlement > settled ||
            storedFinancial > settled || storedLedger > ledgerThrough
        ) {
            require(protection == null) { "PostgreSQL 조회 기록이 외부 복원 범위보다 앞섭니다" }
            return false
        }
        require(progress.admissionThrough == admitted && storedMatching == matched)
        if (!financeMayLag) {
            require(storedSettlement == settled && storedFinancial == settled && storedLedger == ledgerThrough)
        }
        checkRunning()
        store.verifyLedgerPrefix(storedLedger)
        if (protection != null) reconcileProtectedLedger()
        checkRunning()
        val verified =
            store.verifySources(
                OrderQuerySourceBounds(admitted, 0, completeFromGenesis = true),
                mapOf(market to OrderQuerySourceBounds(matched, 0, completeFromGenesis = true)),
                mapOf(market to settled),
                progress,
            )
        return verified.lifecycle == OrderQueryLifecycle.READY
    }

    private fun protectedOrdersSettled(): Boolean {
        val fundsState = funds.recoveryState(0)
        val bookState = matching.recoveryState(0)
        return fundsState.issued == bookState.issued &&
            fundsState.matchingAppliedThrough == bookState.issued && fundsState.resultThrough == bookState.resultThrough
    }

    private fun reconcileProtectedLedger() {
        val fundsOrders = ArrayList<OrderQueryRecoveryOrder>()
        val matchingOrders = ArrayList<OrderQueryRecoveryOrder>()
        val balances = ArrayList<Balance>()
        var nextOffset: Int? = 0
        while (nextOffset != null) {
            val page = funds.recoveryState(nextOffset)
            fundsOrders.addAll(page.orders)
            balances.addAll(page.balances)
            nextOffset = page.nextOffset
        }
        nextOffset = 0
        while (nextOffset != null) {
            val page = matching.recoveryState(nextOffset)
            matchingOrders.addAll(page.orders)
            nextOffset = page.nextOffset
        }
        val expectedOrders = fundsOrders.associate { order -> order.orderId to (order.userId to order.remainingQuantity) }
        val actualOrders = matchingOrders.associate { order -> order.orderId to (order.userId to order.remainingQuantity) }
        require(expectedOrders.size == fundsOrders.size && actualOrders.size == matchingOrders.size && expectedOrders == actualOrders) {
            "외부 복원 범위의 자금 예약과 주문장이 일치하지 않습니다"
        }
        val reservations =
            fundsOrders.map { order ->
                ReservationHold(
                    market,
                    order.orderId.value,
                    order.userId,
                    checkNotNull(order.assetId),
                    "ACTIVE",
                    checkNotNull(order.hold).value,
                )
            }
        val definition = context.market
        val scope = LedgerReconciliationScope(definition.marketId, definition.baseAssetId, definition.quoteAssetId)
        val progress = funds.recoveryLedger()
        val report = store.reconcileLedger(scope, fundsRead.position, progress, balances, reservations, ::checkRunning)
        require(report.status == ReconciliationStatus.MATCHED || (progress.issued == 0L && report.status == ReconciliationStatus.EMPTY)) {
            "외부 복원 범위의 잔고와 PostgreSQL 원장이 일치하지 않습니다"
        }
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
