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
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.ledger.reconciliation.ReconciliationStatus
import com.exchange.core.ledger.reconciliation.ReservationHold
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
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
    private val applyBalances: (() -> Boolean)? = null,
    private val protection: SplitRecoveryDurabilityGate? = null,
) : AutoCloseable {
    private val contexts =
        configuration.topology.fundsManifest.markets
            .associateBy { it.market.marketId.value }
    private val streams =
        contexts.mapValues { (_, context) ->
            val marketId = context.market.marketId
            val lineage = configuration.dispatchConfiguration.stream(marketId).matchingLineage
            configuration.forMatching(lineage).matchingConfiguration.resultStream(marketId)
        }
    private val matchingArchives = matchingSources.mapValues { (lineage, source) -> MatchingArchive(lineage, source) }
    private val matchingHeads = contexts.keys.associateWith { MarketHead() }
    private var funds = SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureRecoveryFacts = protection != null)

    private inner class MatchingArchive(
        lineage: ClusterLineage,
        val source: SplitArchiveSource,
    ) {
        private val settings = configuration.forMatching(lineage)
        val markets = streams.filterValues { it.matchingLineage == lineage }.keys
        var projection = SplitArchiveProjection(TradingServiceRole.MATCHING, settings)
        var read = SplitArchiveRead(0, false)
        var origin: String? = null
        var leaderUnavailable = false

        fun rewind() {
            projection = SplitArchiveProjection(TradingServiceRole.MATCHING, settings)
            read = SplitArchiveRead(0, false)
            origin = null
            leaderUnavailable = false
        }
    }

    private class MarketHead {
        var matched = 0L
        var settled = 0L
        val results = ArrayDeque<MatchingResultEnvelope>()
        val settlements = ArrayDeque<ArchiveSettlement>()
    }

    private val codec = OrderQuerySourceCodec(configuration.inputContractVersion)
    private val running = AtomicBoolean(true)
    private val logger = LoggerFactory.getLogger(javaClass)
    private val thread: Thread

    @Volatile
    var balanceStatus = BalanceSourceStatus()
        private set

    private var balanceProjectionError: BalanceQueryCode? = null
    private var fundsRead = SplitArchiveRead(0, false)
    private var admitted = 0L
    private var ledgerThrough = 0L
    private var waitingForKafkaLedger = false
    private var fundsOrigin: String? = null
    private val admissions = ArrayDeque<FundsOrderDispatch>()
    private val ledger = ArrayDeque<FundsLedgerBatch>()
    private val emptyPositions = contexts.keys.associateWith { 0L }
    private var saved = SavedSequences(0L, emptyPositions, emptyPositions, emptyPositions, 0L)

    @Volatile
    var verifiedConfigurationVersion: Long? = null
        private set

    @Volatile
    var configurationVerificationFailed = false
        private set

    private val targetVersion = configuration.topology.fundsManifest.configurationVersion
    private val protectedMarket get() = matchingHeads.values.single()
    private val protectedArchive get() = matchingArchives.values.single()
    private val settlementsEmpty get() = matchingHeads.values.all { it.settlements.isEmpty() }

    private data class SavedSequences(
        val admissions: Long,
        val matches: Map<String, Long>,
        val settlements: Map<String, Long>,
        val financial: Map<String, Long>,
        val ledger: Long,
    ) {
        fun wentBackFrom(previous: SavedSequences): Boolean =
            admissions < previous.admissions || ledger < previous.ledger ||
                matches.any { (market, through) -> through < previous.matches.getValue(market) } ||
                settlements.any { (market, through) -> through < previous.settlements.getValue(market) } ||
                financial.any { (market, through) -> through < previous.financial.getValue(market) }
    }

    init {
        require(configuration.archiveQueryEnabled && namespace.fundsLineage == configuration.fundsLineage)
        require(namespace.markets == contexts.keys)
        require(matchingSources.keys == streams.values.map { it.matchingLineage }.toSet())
        require(protection == null || contexts.size == 1) { "외부 복원 보호는 단일 마켓에서만 지원합니다" }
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
            verifiedConfigurationVersion = null
            for (source in listOf(fundsSource) + matchingArchives.values.map { it.source }) {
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
                        streams,
                        contexts,
                        configuration.topologySha256,
                        settlementEnabled = true,
                        activation = configuration.orderQueryMarketActivation(),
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
                    verifiedConfigurationVersion = null
                    Thread.sleep(20)
                    continue
                }
                val progress = store.progress()
                val durable = savedSequences(progress)
                if (cut != null) {
                    val protected = cut.progress
                    require(
                        durable.admissions <= protected.admissions && durable.matches.values.single() <= protected.results &&
                            durable.settlements.values.single() <= protected.settlements &&
                            durable.financial.values.single() <= protected.settlements &&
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
                val archiveCaughtUp =
                    fundsRead.caughtUp && funds.isReady && funds.activeConfigurationVersion == targetVersion &&
                        matchingArchives.values.all { archive ->
                            archive.read.caughtUp && archive.projection.isReady &&
                                archive.projection.activeConfigurationVersion == targetVersion
                        }
                val queryCaughtUp = archiveCaughtUp && admissions.isEmpty() && matchingHeads.values.all { it.results.isEmpty() }
                val financeMayLag = protection == null && waitingForKafkaLedger
                if (!verified && queryCaughtUp && ((ledger.isEmpty() && settlementsEmpty) || financeMayLag)) {
                    val ordersSettled = protection == null || protectedOrdersSettled()
                    if (cut != null) {
                        val protected = cut.progress
                        require(
                            admitted == protected.admissions && protectedMarket.matched == protected.results &&
                                protectedMarket.settled == protected.settlements &&
                                ledgerThrough == protected.ledger,
                        ) { "Archive의 업무 진행 위치와 외부 복원 범위가 다릅니다" }
                    }
                    verified = ordersSettled && verifyCatchUp(financeMayLag)
                    if (verified) verifiedConfigurationVersion = targetVersion
                }
                val balancesAdvanced = projectBalances()
                if (verified && balanceProjectionError == null && !balancesAdvanced) {
                    protection?.projectionReady(fundsRead, protectedArchive.read, ledgerThrough)
                }
                if (!advanced && !balancesAdvanced) Thread.sleep(20)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (failure: Exception) {
                if (!running.get()) break
                verifiedConfigurationVersion = null
                balanceStatus = BalanceSourceStatus(error = BalanceQueryCode.QUERY_UNAVAILABLE)
                protection?.suspendOrders(OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE)
                val brokenActivationHistory = configuration.previousConfiguration != null && failure is SplitArchiveContinuityException
                if (brokenActivationHistory || failure is IllegalArgumentException || failure is OrderQueryWriteConflictException ||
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
                    configurationVerificationFailed = true
                    balanceStatus = BalanceSourceStatus(error = BalanceQueryCode.QUERY_INCONSISTENT)
                    if (initialized || configuration.previousConfiguration == null) {
                        runCatching { store.block(failure.message ?: "Archive 조회 원본 불일치") }
                    }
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
        var advanced = false
        // Kafka 또는 한 매칭 담당을 기다리는 동안에도 다른 마켓의 접수를 쌓인 원장 한도 내에서 읽는다.
        val canReadWhileSourcesLag =
            (waitingForKafkaLedger || (matchingArchives.size > 1 && ledger.isEmpty())) &&
                ledger.size < FundsLedgerRecovery.MAX_RETAINED_ENTRIES &&
                ledger.sumOf { it.canonicalBytes } < FundsLedgerRecovery.MAX_RETAINED_BYTES &&
                matchingHeads.values.sumOf { it.settlements.size } < FundsLedgerRecovery.MAX_RETAINED_ENTRIES
        if (admissions.isEmpty() && ((ledger.isEmpty() && settlementsEmpty) || canReadWhileSourcesLag)) {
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
                    for (entry in facts.settlements) {
                        val head = matchingHeads.getValue(entry.fact.stream.marketId.value)
                        head.settlements.addLast(entry)
                        head.settled = entry.fact.resultSequence
                    }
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

        for (archive in matchingArchives.values) {
            val markets = archive.markets
            if (markets.all { matchingHeads.getValue(it).results.isEmpty() }) {
                checkRunning()
                val previousPosition = archive.read.position
                try {
                    archive.read =
                        read(archive.source, previousPosition, cut?.matching?.appliedThrough) { frame ->
                            if (cut != null && archive.origin == null) {
                                archive.origin = splitRecoveryOrigin(frame)
                                require(cut.matchingOrigin == archive.origin) { "매칭 Archive와 외부 사본의 시작 기록이 다릅니다" }
                            }
                            for (result in archive.projection.apply(frame).matching) {
                                val market = result.stream.marketId.value
                                require(market in markets) { "다른 마켓의 매칭 결과를 읽었습니다" }
                                val head = matchingHeads.getValue(market)
                                head.results.addLast(result)
                                head.matched = result.resultSequence
                            }
                        }
                    archive.leaderUnavailable = false
                } catch (failure: SplitArchiveLeaderUnavailableException) {
                    if (matchingArchives.size == 1) throw failure
                    archive.read = archive.read.copy(caughtUp = false)
                    if (!archive.leaderUnavailable) logger.warn("매칭 Archive 리더를 기다립니다: markets={}", markets)
                    archive.leaderUnavailable = true
                }
                advanced = advanced || archive.read.position != previousPosition
            }
        }
        for ((market, head) in matchingHeads) {
            projectMatching(market, head)
            projectSettlements(market, head)
        }
        return previousFunds != fundsRead.position || advanced
    }

    private fun projectMatching(
        market: String,
        head: MarketHead,
    ) {
        while (head.results.isNotEmpty()) {
            checkRunning()
            val page =
                sourcePage(head.results, encode = { codec.resultBytes(0, it) }) { fact ->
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
            val through = maxOf(saved.matches.getValue(market), page.last().first.resultSequence)
            saved = saved.copy(matches = saved.matches + (market to through))
            repeat(page.size) { head.results.removeFirst() }
        }
    }

    private fun projectSettlements(
        market: String,
        head: MarketHead,
    ) {
        val confirmedLedgerThrough = ledger.firstOrNull()?.sequence?.minus(1) ?: ledgerThrough
        while (head.settlements.isNotEmpty()) {
            val page = ArrayList<SettlementFact>(MAX_SETTLEMENT_PAGE_ENTRIES)
            var remainingBytes = SettlementFact.MAX_CANONICAL_BYTES
            for (pending in head.settlements) {
                val fact = pending.fact
                if (fact.resultSequence > saved.matches.getValue(market) || pending.ledgerThrough > confirmedLedgerThrough ||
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
            saved = saved.copy(settlements = saved.settlements + (market to maxOf(saved.settlements.getValue(market), stored)))

            // 원장과 정산 분개가 커밋된 뒤 금융 완료를 반영한다.
            checkRunning()
            val watermark = MatchingFundsSettledAck(streams.getValue(market), last, contexts.getValue(market))
            if (page.size == 1) store.applyFinancial(watermark) else store.applyFinancialPage(page.first().resultSequence, watermark)
            saved = saved.copy(financial = saved.financial + (market to maxOf(saved.financial.getValue(market), last)))
            repeat(page.size) { head.settlements.removeFirst() }
        }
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
            val advanced = applyPage()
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
            progress.matchingThrough,
            progress.settlementThrough,
            progress.financialThrough,
            store.ledgerThrough(),
        )
    }

    private fun rewind() {
        // DB 백업의 순번이 뒤로 이동하면 남아 있는 로그 처음부터 원문과 커밋 순번을 다시 대조한다.
        funds = SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureRecoveryFacts = protection != null)
        matchingArchives.values.forEach { it.rewind() }
        matchingHeads.values.forEach { head ->
            head.results.clear()
            head.settlements.clear()
            head.matched = 0
            head.settled = 0
        }
        fundsRead = SplitArchiveRead(0, false)
        admitted = 0
        verifiedConfigurationVersion = null
        ledgerThrough = 0
        waitingForKafkaLedger = false
        fundsOrigin = null
        balanceProjectionError = null
        admissions.clear()
        ledger.clear()
    }

    private fun verifyCatchUp(financeMayLag: Boolean): Boolean {
        checkRunning()
        val progress = store.progress()
        require(progress.lifecycle != OrderQueryLifecycle.BLOCKED)
        val matched = matchingHeads.mapValues { (_, head) -> head.matched }
        val settled = matchingHeads.mapValues { (_, head) -> head.settled }
        checkRunning()
        val storedLedger = store.ledgerThrough()
        val databaseAhead =
            matchingHeads.any { (market, head) ->
                progress.matchingThrough.getValue(market) > head.matched ||
                    progress.settlementThrough.getValue(market) > head.settled || progress.financialThrough.getValue(market) > head.settled
            }
        if (progress.admissionThrough > admitted || databaseAhead || storedLedger > ledgerThrough) {
            require(protection == null) { "PostgreSQL 조회 기록이 외부 복원 범위보다 앞섭니다" }
            return false
        }
        require(progress.admissionThrough == admitted && progress.matchingThrough == matched)
        if (!financeMayLag) {
            require(progress.settlementThrough == settled && progress.financialThrough == settled && storedLedger == ledgerThrough)
        }
        checkRunning()
        store.verifyLedgerPrefix(storedLedger)
        if (protection != null) reconcileProtectedLedger()
        checkRunning()
        val verified =
            store.verifySources(
                OrderQuerySourceBounds(admitted, 0, completeFromGenesis = true),
                matched.mapValues { (_, through) -> OrderQuerySourceBounds(through, 0, completeFromGenesis = true) },
                settled,
                progress,
            )
        return verified.lifecycle == OrderQueryLifecycle.READY
    }

    private fun protectedOrdersSettled(): Boolean {
        val fundsState = funds.recoveryState(0)
        val bookState = protectedArchive.projection.recoveryState(0)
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
            val page = protectedArchive.projection.recoveryState(nextOffset)
            matchingOrders.addAll(page.orders)
            nextOffset = page.nextOffset
        }
        val expectedOrders = fundsOrders.associate { order -> order.orderId to (order.userId to order.remainingQuantity) }
        val actualOrders = matchingOrders.associate { order -> order.orderId to (order.userId to order.remainingQuantity) }
        require(expectedOrders.size == fundsOrders.size && actualOrders.size == matchingOrders.size && expectedOrders == actualOrders) {
            "외부 복원 범위의 자금 예약과 주문장이 일치하지 않습니다"
        }
        val definition = contexts.values.single().market
        val reservations =
            fundsOrders.map { order ->
                ReservationHold(
                    definition.marketId.value,
                    order.orderId.value,
                    order.userId,
                    checkNotNull(order.assetId),
                    "ACTIVE",
                    checkNotNull(order.hold).value,
                )
            }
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
