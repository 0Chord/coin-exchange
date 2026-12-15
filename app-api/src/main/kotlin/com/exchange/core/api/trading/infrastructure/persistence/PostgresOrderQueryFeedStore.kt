package com.exchange.core.api.trading.infrastructure.persistence

import com.exchange.core.api.trading.application.OrderQueryLifecycle
import com.exchange.core.api.trading.application.OrderQueryOrderState
import com.exchange.core.api.trading.application.OrderQueryRecord
import com.exchange.core.api.trading.application.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.port.MAX_LEDGER_PAGE_ENTRIES
import com.exchange.core.api.trading.application.port.MAX_SETTLEMENT_PAGE_ENTRIES
import com.exchange.core.api.trading.application.port.MAX_SOURCE_PAGE_BYTES
import com.exchange.core.api.trading.application.port.MAX_SOURCE_PAGE_ENTRIES
import com.exchange.core.api.trading.application.port.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.application.port.OrderQueryMarketActivation
import com.exchange.core.api.trading.application.port.OrderQueryOriginsPendingException
import com.exchange.core.api.trading.application.port.OrderQuerySourceBounds
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import com.exchange.core.api.trading.application.port.OrderQueryWriteConflictException
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.reconciliation.LedgerReconciliation
import com.exchange.core.ledger.reconciliation.LedgerReconciliationReport
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.ledger.reconciliation.ReservationHold
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.TradingMarketContext
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.support.TransactionSynchronizationManager
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.sql.ResultSet
import java.sql.Statement
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** A의 namespace 행 잠금으로 쓰기를 직렬화하고 정규화 전 원본 중복을 먼저 판정한다. */
class PostgresOrderQueryFeedStore(
    private val query: PostgresOrderQueryStore,
    private val jdbc: NamedParameterJdbcTemplate,
) : OrderQueryFeedStore {
    private val mapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
    private val parameters = mapOf("namespace" to query.namespaceKey)
    private lateinit var consumerId: String
    private lateinit var streams: Map<String, MatchingResultStream>
    private lateinit var contexts: Map<String, TradingMarketContext>
    private var settlementEnabled = false

    override fun initialize(
        consumerId: String,
        streams: Map<String, MatchingResultStream>,
        contexts: Map<String, TradingMarketContext>,
        sourceIdentity: String?,
        settlementEnabled: Boolean,
        activation: OrderQueryMarketActivation?,
    ) {
        require(consumerId.isNotBlank() && consumerId.length <= 256 && consumerId.none(Character::isISOControl))
        require(sourceIdentity == null || sourceIdentity.matches(Regex("[a-f0-9]{64}")))
        require(activation == null || (settlementEnabled && sourceIdentity != null && activation.previousSourceIdentities.isNotEmpty()))
        require(streams.isNotEmpty() && streams.keys == contexts.keys && streams.keys.containsAll(query.namespace.markets))
        streams.forEach { (market, stream) ->
            require(stream.marketId.value == market && stream.fundsLineage == query.namespace.fundsLineage)
            require(contexts.getValue(market).market.marketId == stream.marketId)
        }
        val sourceConfiguration =
            mutableMapOf<String, Any?>(
                "streams" to streams.toSortedMap(),
                "contexts" to contexts.toSortedMap(),
                "sourceIdentity" to sourceIdentity,
            )
        if (settlementEnabled) sourceConfiguration["settlementEnabled"] = true
        val configuration = mapper.writeValueAsString(sourceConfiguration)
        val initializeProjection = {
            query.withTransaction {
                if (activation == null) query.initialize() else query.initializeForMarketActivation()
                val storedMarkets = query.lockSupportedMarkets()
                if (activation != null) requirePublishedAssetScales(activation.requiredPreviousAssetScales, activation.assetScales)
                val configurationParameters = parameters + mapOf("consumer" to consumerId, "configuration" to configuration)
                jdbc.update(
                    """
                    insert into order_query.feed_consumer(namespace, consumer_id, configuration_payload)
                    values (:namespace, :consumer, cast(:configuration as jsonb)) on conflict (namespace) do nothing
                    """.trimIndent(),
                    configurationParameters,
                )
                val storedConfiguration =
                    jdbc.queryForObject(
                        """
                        select configuration_payload::text from order_query.feed_consumer
                        where namespace = :namespace and consumer_id = :consumer
                        """.trimIndent(),
                        configurationParameters,
                        String::class.java,
                    )
                val registered = mapper.readTree(checkNotNull(storedConfiguration))
                val desired = mapper.readTree(configuration)
                if (registered != desired) {
                    require(
                        activation != null && registered.path("sourceIdentity").isString &&
                            registered.path("sourceIdentity").asString() in activation.previousSourceIdentities &&
                            registered.path("settlementEnabled").asBoolean(false) && settlementEnabled &&
                            storedMarkets.size < query.namespace.markets.size && query.namespace.markets.containsAll(storedMarkets),
                    ) { "source identity differs from the durable checkpoint" }
                    require(
                        registered.path("streams").size() == storedMarkets.size &&
                            registered.path("contexts").size() == storedMarkets.size &&
                            storedMarkets.all { market ->
                                registered.path("streams").path(market) == desired.path("streams").path(market) &&
                                    registered.path("contexts").path(market) == desired.path("contexts").path(market)
                            },
                    ) { "existing order query market assignment changed" }
                    val previousProgress =
                        jdbc.queryForList(
                            "select market_id from order_query.feed_stream where namespace = :namespace",
                            parameters,
                            String::class.java,
                        )
                    require(previousProgress.toSet() == storedMarkets) { "stored stream checkpoints differ from the active markets" }
                    query.addActivatedMarkets()
                    jdbc.update(
                        """
                        update order_query.feed_consumer
                        set configuration_payload = cast(:configuration as jsonb),
                            initial_sources_verified = false, bootstrap_complete = false
                        where namespace = :namespace and consumer_id = :consumer
                        """.trimIndent(),
                        configurationParameters,
                    )
                } else {
                    require(storedMarkets == query.namespace.markets) { "stored query markets differ from the current configuration" }
                }
                query.lockedProgress()
                streams.keys.forEach { market ->
                    jdbc.update(
                        """
                        insert into order_query.feed_stream(namespace, market_id) values (:namespace, :market)
                        on conflict (namespace, market_id) do nothing
                        """.trimIndent(),
                        parameters + ("market" to market),
                    )
                }
            }
        }
        if (activation == null) guarded(initializeProjection) else initializeProjection()
        this.consumerId = consumerId
        this.streams = streams.toMap()
        this.contexts = contexts.toMap()
        this.settlementEnabled = settlementEnabled
    }

    override fun progress(): OrderQueryFeedProgress = guarded { query.withTransaction { lockedProgress() } }

    internal fun publishCatalogIfCurrent(
        sourceIdentity: String,
        markets: Set<String>,
        assetScales: Map<String, Int>,
        publish: () -> Unit,
    ) {
        if (!::consumerId.isInitialized) return
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "catalog publication requires its own transactions" }
        val newlyBound =
            query.withTransaction {
                if (!catalogIsCurrent(sourceIdentity, markets)) return@withTransaction false
                val stored = publishedAssetScales()
                requireSamePublishedScales(stored, assetScales)
                val missing = assetScales.filterKeys { it !in stored }
                if (missing.isEmpty()) {
                    publish()
                } else {
                    jdbc.batchUpdate(
                        """
                        insert into order_query.published_asset_scale(namespace, asset_id, scale)
                        values (:namespace, :asset, :scale)
                        """.trimIndent(),
                        missing.entries.map { (asset, scale) -> parameters + mapOf("asset" to asset, "scale" to scale) }.toTypedArray(),
                    )
                }
                missing.isNotEmpty()
            }
        if (newlyBound) {
            // 새 자릿수가 DB에서 확정된 뒤 Redis에 공개한다. 중간에 배치가 바뀌었다면 새 작성자가 게시한다.
            query.withTransaction {
                if (catalogIsCurrent(sourceIdentity, markets)) {
                    check(publishedAssetScales() == assetScales) { "published asset scale binding disappeared" }
                    publish()
                }
            }
        }
    }

    internal fun verifyActivationAssetScales(
        sourceIdentities: Set<String>,
        requiredPreviousAssets: Set<String>,
        candidateScales: Map<String, Int>,
    ) {
        query.withTransaction {
            query.lockSupportedMarkets()
            val sourceIdentity =
                jdbc
                    .query(
                        "select configuration_payload ->> 'sourceIdentity' from order_query.feed_consumer where namespace = :namespace",
                        parameters,
                    ) { row, _ -> row.getString(1) }
                    .singleOrNull()
            if (sourceIdentity == null || sourceIdentity !in sourceIdentities) {
                throw OrderQueryInconsistentException("activation asset scale source identity differs")
            }
            requirePublishedAssetScales(requiredPreviousAssets, candidateScales)
        }
    }

    private fun requirePublishedAssetScales(
        requiredPreviousAssets: Set<String>,
        candidateScales: Map<String, Int>,
    ) {
        val stored = publishedAssetScales()
        if (!stored.keys.containsAll(requiredPreviousAssets)) {
            throw OrderQueryInconsistentException("previous asset scale has not been durably published")
        }
        requireSamePublishedScales(stored, candidateScales)
    }

    private fun publishedAssetScales(): Map<String, Int> =
        jdbc
            .query(
                "select asset_id, scale from order_query.published_asset_scale where namespace = :namespace",
                parameters,
            ) { row, _ -> row.getString("asset_id") to row.getInt("scale") }
            .toMap()

    private fun requireSamePublishedScales(
        stored: Map<String, Int>,
        requested: Map<String, Int>,
    ) {
        if (stored.any { (asset, scale) -> requested[asset] != scale }) {
            throw OrderQueryInconsistentException("published asset scale differs")
        }
    }

    private fun catalogIsCurrent(
        sourceIdentity: String,
        markets: Set<String>,
    ): Boolean {
        // 마켓 전환과 같은 행을 잠가 이전 작성자가 Redis 목록을 다시 열지 못하게 한다.
        if (query.lockSupportedMarkets() != markets || query.lockedProgress().lifecycle != OrderQueryLifecycle.READY) return false
        return jdbc.queryForObject(
            """
            select exists (
                select 1 from order_query.feed_consumer
                where namespace = :namespace and consumer_id = :consumer
                  and initial_sources_verified and bootstrap_complete
                  and configuration_payload ->> 'sourceIdentity' = :source
            )
            """.trimIndent(),
            parameters + mapOf("consumer" to consumerId, "source" to sourceIdentity),
            Boolean::class.javaObjectType,
        ) == true
    }

    override fun verifySources(
        admission: OrderQuerySourceBounds,
        matching: Map<String, OrderQuerySourceBounds>,
        financial: Map<String, Long>,
        expectedBeforeRead: OrderQueryFeedProgress?,
    ): OrderQueryFeedProgress =
        guarded {
            val verifiedProgress =
                query.withTransaction {
                    val current = lockedProgress()
                    if (current.lifecycle == OrderQueryLifecycle.BLOCKED) return@withTransaction current
                    require(matching.keys == streams.keys) { "source market assignment changed" }
                    require(financial.isEmpty() || financial.keys == streams.keys) { "financial source market assignment changed" }
                    val beforeRead = expectedBeforeRead ?: current
                    require(beforeRead.consumerId == current.consumerId && beforeRead.appliedRevision <= current.appliedRevision)
                    require(beforeRead.admissionThrough <= current.admissionThrough)
                    require(beforeRead.matchingThrough.keys == streams.keys && beforeRead.financialThrough.keys == streams.keys)
                    streams.keys.forEach { market ->
                        require(beforeRead.matchingThrough.getValue(market) <= current.matchingThrough.getValue(market))
                        require(beforeRead.financialThrough.getValue(market) <= current.financialThrough.getValue(market))
                    }
                    val consumer = consumer()
                    if (!consumer.sourcesVerified) {
                        require(admission.completeFromGenesis && matching.values.all { it.completeFromGenesis }) {
                            "source history has no proven bootstrap"
                        }
                    }
                    requireBounds(admission, current.admissionThrough, beforeRead.admissionThrough)
                    matching.forEach { (market, bounds) ->
                        requireBounds(bounds, current.matchingThrough.getValue(market), beforeRead.matchingThrough.getValue(market))
                    }
                    // 소스를 읽는 동안 다른 WAS가 이미 저장한 prefix는 source 회귀로 판정하지 않는다.
                    var backlog = maxOf(0L, Math.subtractExact(admission.issued, current.admissionThrough))
                    matching.forEach { (market, bounds) ->
                        val pending = maxOf(0L, Math.subtractExact(bounds.issued, current.matchingThrough.getValue(market)))
                        backlog = Math.addExact(backlog, pending)
                    }
                    financial.forEach { (market, through) ->
                        val applied = current.financialThrough.getValue(market)
                        require(through >= beforeRead.financialThrough.getValue(market)) { "financial source prefix regressed" }
                        val head = minOf(through, matching.getValue(market).issued)
                        backlog = Math.addExact(backlog, maxOf(0L, Math.subtractExact(head, applied)))
                    }
                    val ready = consumer.bootstrapComplete || backlog == 0L
                    jdbc.update(
                        """
                        update order_query.feed_consumer set initial_sources_verified = true, bootstrap_complete = :ready
                        where namespace = :namespace
                        """.trimIndent(),
                        parameters + ("ready" to ready),
                    )
                    val progress = query.lockedProgress()
                    query.observe(maxOf(progress.observedRevision, Math.addExact(progress.appliedRevision, backlog)))
                    query.transitionLifecycle(if (ready) OrderQueryLifecycle.READY else OrderQueryLifecycle.INITIALIZING)
                    lockedProgress()
                }
            query.verifySourceReads()
            verifiedProgress
        }

    override fun applyAdmission(
        fact: FundsOrderDispatch,
        canonicalPayload: ByteArray,
    ): Long = guarded { query.withTransaction { writeAdmission(fact, canonicalPayload) } }

    override fun applyAdmissionPage(facts: List<Pair<FundsOrderDispatch, ByteArray>>) = applySourcePage(facts, ::writeAdmission)

    private fun writeAdmission(
        fact: FundsOrderDispatch,
        canonicalPayload: ByteArray,
    ): Long =
        applySource(
            kind = "ADMISSION",
            key = "funds",
            sequence = fact.admissionSequence,
            payload = canonicalPayload,
            projected = fact.order.marketId.value in query.namespace.markets,
        ) { current ->
            require(!fact.isCancellation && fact.admissionSequence == Math.addExact(current.admissionThrough, 1))
            requireOrigin(fact)
            val records = if (fact.order.marketId.value in query.namespace.markets) listOf(admissionRecord(fact)) else emptyList()
            query.applyNextFeedBatch(fact.admissionSequence, records)
        }

    override fun applyMatching(
        fact: MatchingResultEnvelope,
        canonicalPayload: ByteArray,
    ): Long = guarded { query.withTransaction { writeMatching(fact, canonicalPayload) } }

    override fun applyMatchingPage(facts: List<Pair<MatchingResultEnvelope, ByteArray>>) = applySourcePage(facts, ::writeMatching)

    private fun writeMatching(
        fact: MatchingResultEnvelope,
        canonicalPayload: ByteArray,
    ): Long =
        applySource(
            kind = "MATCHING",
            key = fact.stream.marketId.value,
            sequence = fact.resultSequence,
            payload = canonicalPayload,
            projected = fact.stream.marketId.value in query.namespace.markets,
        ) { current ->
            val market = fact.stream.marketId.value
            require(fact.stream == streams[market] && fact.input.context == contexts[market]) { "matching source identity changed" }
            require(fact.resultSequence == Math.addExact(current.matchingThrough.getValue(market), 1))
            requireOrigin(fact.input)
            require(
                fact.effects
                    .map { it.orderId }
                    .distinct()
                    .size == fact.effects.size,
            )
            if (fact.outcome == MatchingOutcome.CANCEL_REJECTED) require(fact.effects.isEmpty())
            val origins = fact.effects.map { it.origin } + fact.input
            origins.forEach { origin ->
                requireOrigin(origin)
                require(origin.order.marketId == fact.stream.marketId)
                if (origin.admissionSequence > current.admissionThrough) throw OrderQueryOriginsPendingException(origin.admissionSequence)
            }
            val records =
                if (market in query.namespace.markets) {
                    fact.effects.map { effect -> project(effect, fact, current.financialThrough.getValue(market)) }
                } else {
                    emptyList()
                }
            query.applyNextFeedBatch(current.admissionThrough, records)
        }

    override fun applyFinancial(watermark: MatchingFundsSettledAck): Long =
        guarded {
            query.withTransaction {
                val current = lockedProgress()
                val market = financialMarket(current, watermark)
                require(watermark.through >= 0)
                val applied = current.financialThrough.getValue(market)
                if (watermark.through <= applied) return@withTransaction current.appliedRevision
                val matching = current.matchingThrough.getValue(market)
                // 이미 수집한 미정산 결과는 하나씩 갱신해 단일 결과의 maker/taker 상한을 지킨다.
                val through = if (applied < matching) minOf(watermark.through, Math.addExact(applied, 1)) else watermark.through
                storeFinancial(current.admissionThrough, market, watermark.stream, through)
            }
        }

    override fun applyFinancialPage(
        firstSequence: Long,
        watermark: MatchingFundsSettledAck,
    ): Long {
        val last = watermark.through
        require(firstSequence > 0 && last >= firstSequence && last - firstSequence < MAX_SETTLEMENT_PAGE_ENTRIES)
        return guarded {
            query.withTransaction {
                val current = lockedProgress()
                val market = financialMarket(current, watermark)
                require(settlementEnabled)
                val applied = current.financialThrough.getValue(market)
                if (applied >= last) return@withTransaction current.appliedRevision
                if (applied < firstSequence - 1 ||
                    current.matchingThrough.getValue(market) < last || current.settlementThrough.getValue(market) < last
                ) {
                    // 저장 위치가 뒤로 이동한 경우 다음 수집 반복에서 재조회하고 재생한다.
                    throw OrderQueryUnavailableException("금융 완료 페이지의 매칭과 정산 저장 위치가 부족합니다")
                }

                var revision = current.appliedRevision
                for (through in applied + 1..last) {
                    revision = storeFinancial(current.admissionThrough, market, watermark.stream, through)
                }
                revision
            }
        }
    }

    private fun financialMarket(
        current: OrderQueryFeedProgress,
        watermark: MatchingFundsSettledAck,
    ): String {
        require(current.lifecycle != OrderQueryLifecycle.BLOCKED)
        val market = watermark.stream.marketId.value
        require(watermark.stream == streams[market] && watermark.context == contexts[market]) { "financial source identity changed" }
        return market
    }

    private fun storeFinancial(
        admissionThrough: Long,
        market: String,
        stream: MatchingResultStream,
        through: Long,
    ): Long {
        val records =
            query.recordsAwaitingFinancial(market, through).map { record ->
                require(record.resultStream == stream)
                record.copy(financialThrough = through)
            }
        val revision = query.applyNextFeedBatch(admissionThrough, records)
        jdbc.update(
            "update order_query.feed_stream set financial_through = :through where namespace = :namespace and market_id = :market",
            parameters + mapOf("market" to market, "through" to through),
        )
        return revision
    }

    override fun applySettlement(fact: SettlementFact): Long = applySettlementPage(listOf(fact))

    override fun applySettlementPage(facts: List<SettlementFact>): Long {
        require(facts.size in 1..MAX_SETTLEMENT_PAGE_ENTRIES)
        require(facts.sumOf { it.canonicalBytes } <= SettlementFact.MAX_CANONICAL_BYTES)
        val stream = facts.first().stream
        val market = stream.marketId.value
        return guarded {
            query.withTransaction {
                val current = lockedProgress()
                require(settlementEnabled && current.lifecycle != OrderQueryLifecycle.BLOCKED)
                require(stream == streams[market]) { "settlement source identity changed" }
                val context = contexts.getValue(market)
                val storedThrough = current.settlementThrough.getValue(market)
                var writtenThrough = storedThrough
                var previousSequence: Long? = null
                val newSettlements = ArrayList<SettlementWrite>()
                for (fact in facts) {
                    val sequence = fact.resultSequence
                    require(fact.stream == stream) { "settlement page contains different sources" }
                    previousSequence?.let { require(sequence == Math.addExact(it, 1)) { "settlement page has a gap" } }
                    previousSequence = sequence

                    val resultParameters = parameters + mapOf("market" to market, "resultSequence" to sequence)
                    val settlements = settlementWrites(fact, context, resultParameters)
                    if (sequence <= storedThrough) {
                        val storedCount =
                            jdbc.queryForObject(
                                """
                                select count(*) from order_query.settlement_transaction
                                where namespace = :namespace and market_id = :market and result_sequence = :resultSequence
                                """.trimIndent(),
                                resultParameters,
                                Long::class.java,
                            )
                        if (storedCount != settlements.size.toLong()) {
                            throw OrderQueryWriteConflictException("settlement result $market/$sequence has different fills")
                        }
                        for ((header, postings) in settlements) requireStoredSettlement(header, postings)
                    } else {
                        require(sequence == Math.addExact(writtenThrough, 1)) { "settlement source prefix has a gap" }
                        newSettlements.addAll(settlements)
                        writtenThrough = sequence
                    }
                }
                if (writtenThrough > storedThrough) {
                    insertSettlements(newSettlements)
                    jdbc.update(
                        """
                        update order_query.feed_stream set settlement_through = :through
                        where namespace = :namespace and market_id = :market
                        """.trimIndent(),
                        parameters + mapOf("market" to market, "through" to writtenThrough),
                    )
                }
                facts.last().resultSequence
            }
        }
    }

    private fun settlementWrites(
        fact: SettlementFact,
        context: TradingMarketContext,
        resultParameters: Map<String, Any>,
    ): List<SettlementWrite> =
        fact.fills.map { fill ->
            val trade = fill.trade
            val transaction = fill.transaction
            val settlementId = TradingIdentifiers.settlement(fact.stream.fundsLineage, context.ordinal, trade.engineSequence)
            require(transaction.ledgerTransactionId == settlementId) { "settlement identity differs from the source" }
            require(transaction.occurredAt.nano % 1_000 == 0) { "settlement timestamp exceeds PostgreSQL precision" }
            val header =
                resultParameters +
                    mapOf(
                        "settlementId" to settlementId,
                        "sourceEventId" to transaction.sourceEventId,
                        "engineSequence" to trade.engineSequence,
                        "makerOrderId" to trade.makerOrderId.value,
                        "takerOrderId" to trade.takerOrderId.value,
                        "makerUserId" to trade.makerUserId.value,
                        "takerUserId" to trade.takerUserId.value,
                        "takerSide" to trade.side.name,
                        "baseAssetId" to context.market.baseAssetId.value,
                        "quoteAssetId" to context.market.quoteAssetId.value,
                        "price" to trade.price.value,
                        "quantity" to trade.quantity.value,
                        "makerFee" to fill.makerFee.value,
                        "takerFee" to fill.takerFee.value,
                        "occurredAt" to OffsetDateTime.ofInstant(transaction.occurredAt, ZoneOffset.UTC),
                    )
            SettlementWrite(header, transaction.postings)
        }

    override fun ledgerThrough(): Long =
        checkNotNull(
            jdbc.queryForObject(
                "select coalesce(max(sequence), 0) from order_query.funds_ledger_batch where namespace = :namespace",
                parameters,
                Long::class.java,
            ),
        )

    override fun verifyLedgerPrefix(through: Long) {
        require(through >= 0L)
        if (through == 0L) return
        val found =
            jdbc.queryForObject(
                "select count(*) from order_query.funds_ledger_batch where namespace = :namespace and sequence <= :through",
                parameters + ("through" to through),
                Long::class.java,
            )
        if (found != through) throw ledgerIncomplete("자금 원본에서 회수한 원장 범위에 누락이 있다")
    }

    /** 호출자가 namespace 잠금을 쥔 트랜잭션에서, 이미 커밋된 분개만 제한해 읽는다. */
    internal fun readLedgerPage(after: Long): List<FundsLedgerBatch> {
        val page = ArrayList<FundsLedgerBatch>(MAX_LEDGER_PAGE_ENTRIES)
        var remainingBytes = FundsLedgerRecovery.MAX_RETAINED_BYTES
        jdbc.jdbcTemplate
            .queryForStream(
                """
                select sequence, log_position, transactions from order_query.funds_ledger_batch
                where namespace = ? and sequence > ? order by sequence limit ?
                """.trimIndent(),
                PreparedStatementSetter { statement ->
                    statement.fetchSize = 1
                    statement.setString(1, parameters.getValue("namespace"))
                    statement.setLong(2, after)
                    statement.setInt(3, MAX_LEDGER_PAGE_ENTRIES)
                },
                RowMapper { row, _ -> decodeStoredLedgerBatch(row) },
            ).use { stream ->
                for (batch in stream.iterator()) {
                    if (batch.canonicalBytes > remainingBytes) break
                    page.add(batch)
                    remainingBytes -= batch.canonicalBytes
                }
            }
        return page
    }

    override fun applyLedgerPage(batches: List<FundsLedgerBatch>): Long = applyLedgerPage(batches, archive = false)

    override fun applyArchiveLedgerPage(batches: List<FundsLedgerBatch>): Long = applyLedgerPage(batches, archive = true)

    private fun applyLedgerPage(
        batches: List<FundsLedgerBatch>,
        archive: Boolean,
    ): Long {
        require(batches.size in 1..MAX_LEDGER_PAGE_ENTRIES)
        require(batches.sumOf { it.canonicalBytes } <= FundsLedgerRecovery.MAX_RETAINED_BYTES)
        // 상위 트랜잭션에 참여하면 커밋 전에 확인 순번을 반환할 수 있다.
        val dataSource = checkNotNull(jdbc.jdbcTemplate.dataSource)
        check(!TransactionSynchronizationManager.hasResource(dataSource)) { "원장 페이지 저장은 독립적으로 커밋해야 한다" }
        validateLedgerPageContents(batches)

        return query.withTransaction {
            // 같은 DB를 쓰는 수집기는 namespace 잠금 안에서 현재 원장 위치를 읽고 저장한다.
            query.lockedProgress()
            val head = readLedgerHead()
            if (kafkaOwnsLedger()) {
                if (!archive) throw OrderQueryWriteConflictException("Kafka가 이 원장을 쓰고 있다")
                if (batches.first().sequence - 1L > head.sequence) {
                    throw ledgerIncomplete("확인할 PostgreSQL 원장 순번이 Archive 원장 페이지보다 뒤에 있다")
                }
                val committed = batches.takeWhile { it.sequence <= head.sequence }
                if (committed.isNotEmpty()) verifyStoredLedger(committed)
                return@withTransaction minOf(head.sequence, batches.last().sequence)
            }
            writeLedgerPageWithLock(batches, head)
            batches.last().sequence
        }
    }

    internal fun kafkaOwnsLedger(): Boolean =
        checkNotNull(
            jdbc.queryForObject(
                "select exists (select 1 from order_query.kafka_funds_ledger_position where namespace = :namespace)",
                parameters,
                Boolean::class.javaObjectType,
            ),
        )

    /** 전환 트랜잭션이 namespace를 잠근 상태에서 Kafka와 비교할 누적 분개 지문을 확인한다. */
    internal fun verifyLedgerDigestThrough(
        through: Long,
        expectedDigest: String,
    ) {
        var sequence = 0L
        var logPosition = 0L
        var digest = FundsLedgerBatch.GENESIS_DIGEST
        while (sequence < through) {
            val page = readLedgerPage(sequence)
            if (page.isEmpty()) throw ledgerIncomplete("전환에 필요한 원장 묶음 ${sequence + 1} 누락")
            for (batch in page) {
                if (batch.sequence != sequence + 1L) throw ledgerIncomplete("전환에 필요한 원장 묶음 ${sequence + 1} 누락")
                if (!batch.followsLogPosition(logPosition)) throw ledgerMismatch("원장 묶음 ${batch.sequence} 적용 위치가 올바르지 않다")
                digest = batch.digestAfter(digest)
                sequence = batch.sequence
                logPosition = batch.logPosition
            }
        }
        if (digest != expectedDigest) throw ledgerMismatch("Kafka와 PostgreSQL 원장 내용이 다르다")
    }

    internal data class LedgerHead(
        val sequence: Long,
        val logPosition: Long,
    )

    internal fun readLedgerHead(): LedgerHead =
        jdbc
            .query(
                """
                select sequence, log_position from order_query.funds_ledger_batch
                where namespace = :namespace order by sequence desc limit 1
                """.trimIndent(),
                parameters,
            ) { row, _ -> LedgerHead(sequence = row.getLong("sequence"), logPosition = row.getLong("log_position")) }
            .singleOrNull() ?: LedgerHead(sequence = 0L, logPosition = 0L)

    internal fun validateLedgerPageContents(batches: List<FundsLedgerBatch>) {
        var previousSequence = batches.first().sequence - 1
        var previousPosition = 0L
        for (batch in batches) {
            if (batch.lineage != query.namespace.fundsLineage) throw ledgerMismatch("원장 묶음 ${batch.sequence}의 출처가 다르다")
            if (batch.sequence - 1 != previousSequence) throw ledgerIncomplete("원장 묶음 ${batch.sequence} 앞의 순번이 연속되지 않는다")
            if (!batch.followsLogPosition(previousPosition)) throw ledgerMismatch("원장 묶음 ${batch.sequence}의 적용 위치가 올바르지 않다")
            previousSequence = batch.sequence
            previousPosition = batch.logPosition
        }
    }

    /** 호출자가 namespace를 잠근 트랜잭션에서 분개를 쓰고, 중복을 포함해 저장된 마지막 순번을 반환한다. */
    internal fun writeLedgerPageWithLock(
        batches: List<FundsLedgerBatch>,
        head: LedgerHead,
    ): Long {
        val overlapCount = batches.indexOfLast { it.sequence <= head.sequence } + 1
        if (overlapCount > 0) verifyStoredLedger(batches.subList(0, overlapCount))
        val firstNew = batches.getOrNull(overlapCount) ?: return head.sequence
        if (firstNew.sequence - 1 != head.sequence) throw ledgerIncomplete("원장 저장 순번 ${firstNew.sequence} 앞에 공백이 있다")
        if (!firstNew.followsLogPosition(head.logPosition)) throw ledgerMismatch("원장 묶음 ${firstNew.sequence}의 적용 위치가 올바르지 않다")

        val rows =
            batches.subList(overlapCount, batches.size).map { batch ->
                parameters +
                    mapOf(
                        "sequence" to batch.sequence,
                        "position" to batch.logPosition,
                        "transactions" to mapper.writeValueAsString(batch.transactions.map(StoredLedgerTransaction::from)),
                    )
            }
        val inserted =
            jdbc.batchUpdate(
                """
                insert into order_query.funds_ledger_batch (namespace, sequence, log_position, transactions)
                values (:namespace, :sequence, :position, cast(:transactions as jsonb))
                """.trimIndent(),
                rows.toTypedArray(),
            )
        check(inserted.size == rows.size && inserted.all { it == 1 || it == Statement.SUCCESS_NO_INFO })
        return batches.last().sequence
    }

    private fun verifyStoredLedger(batches: List<FundsLedgerBatch>) {
        val expected =
            batches.map { batch ->
                mapOf(
                    "sequence" to batch.sequence,
                    "log_position" to batch.logPosition,
                    "transactions" to batch.transactions.map(StoredLedgerTransaction::from),
                )
            }
        jdbc.query(
            """
            select expected.sequence,
                actual.sequence is not null as is_present,
                actual.log_position = expected.log_position and actual.transactions::text = expected.transactions::text as same_batch
            from jsonb_to_recordset(cast(:expected as jsonb)) as expected(sequence bigint, log_position bigint, transactions jsonb)
            left join order_query.funds_ledger_batch actual on actual.namespace = :namespace and actual.sequence = expected.sequence
            order by expected.sequence
            """.trimIndent(),
            parameters + ("expected" to mapper.writeValueAsString(expected)),
            RowCallbackHandler { row ->
                val sequence = row.getLong("sequence")
                if (!row.getBoolean("is_present")) throw ledgerIncomplete("원장 묶음 $sequence 누락")
                if (!row.getBoolean("same_batch")) throw ledgerMismatch("원장 묶음 $sequence 재전송 내용과 저장 내용이 다르다")
            },
        )
    }

    override fun reconcileLedger(
        scope: LedgerReconciliationScope,
        logPosition: Long,
        ledger: FundsLedgerProgress,
        balances: List<Balance>,
        reservations: List<ReservationHold>,
        onReadProgress: () -> Unit,
    ): LedgerReconciliationReport =
        query.withTransaction {
            if (!ledger.completeFromGenesis) throw ledgerIncomplete("첫 금융 변경부터 원장이 보존됐는지 확인할 수 없다")
            val source =
                jdbc.jdbcTemplate.queryForStream(
                    """
                    select sequence, log_position, transactions from order_query.funds_ledger_batch
                    where namespace = ? and sequence <= ? order by sequence
                    """.trimIndent(),
                    PreparedStatementSetter { statement ->
                        statement.fetchSize = 128
                        statement.setString(1, parameters.getValue("namespace"))
                        statement.setLong(2, ledger.issued)
                    },
                    RowMapper { row, _ -> decodeStoredLedgerBatch(row) },
                )
            source.use {
                var previousSequence = 0L
                var previousPosition = 0L
                var digest = FundsLedgerBatch.GENESIS_DIGEST
                val transactions =
                    source.iterator().asSequence().flatMap { batch ->
                        if (batch.sequence != Math.addExact(previousSequence, 1L)) {
                            throw ledgerIncomplete("원장 묶음 ${previousSequence + 1} 누락")
                        }
                        if (!batch.followsLogPosition(previousPosition) || batch.logPosition > logPosition) {
                            throw ledgerMismatch("원장 묶음 ${batch.sequence} 적용 위치가 올바르지 않다")
                        }
                        previousSequence = batch.sequence
                        previousPosition = batch.logPosition
                        digest = batch.digestAfter(digest)
                        if (previousSequence % 128 == 0L) onReadProgress()
                        batch.transactions.asSequence()
                    }
                val report = LedgerReconciliation().compare(scope, transactions, balances, reservations)
                if (previousSequence != ledger.issued) throw ledgerIncomplete("자금 위치까지의 원장이 누락됐다")
                if (digest != ledger.digest) throw ledgerMismatch("자금 클러스터와 저장된 원장 내용이 다르다")
                report
            }
        }

    private fun ledgerIncomplete(message: String) = OrderQueryLedgerException(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, message)

    private fun decodeStoredLedgerBatch(row: ResultSet): FundsLedgerBatch =
        try {
            val payload = mapper.readTree(row.getString("transactions"))
            val stored = mapper.treeToValue(payload, Array<StoredLedgerTransaction>::class.java)
            // JSON 숫자나 문자열이 Kotlin 값으로 강제 변환되며 손상이 숨겨지지 않게 한다.
            val canonical = mapper.readTree(mapper.writeValueAsString(stored))
            require(payload == canonical) { "저장된 원장 필드의 타입이 올바르지 않다" }
            FundsLedgerBatch(
                query.namespace.fundsLineage,
                row.getLong("sequence"),
                row.getLong("log_position"),
                stored.map(StoredLedgerTransaction::toTransaction),
            )
        } catch (failure: RuntimeException) {
            throw ledgerMismatch("저장된 분개를 해석할 수 없다", failure)
        }

    private fun ledgerMismatch(
        message: String,
        cause: Throwable? = null,
    ) = OrderQueryLedgerException(OrderQueryRecoveryFailure.LEDGER_MISMATCH, message, cause)

    private data class StoredLedgerTransaction(
        val id: String,
        val sourceEventId: String,
        val type: LedgerTransactionType,
        val occurredAt: String,
        val postings: List<StoredLedgerPosting>,
    ) {
        fun toTransaction(): LedgerTransaction =
            LedgerTransaction(
                id,
                sourceEventId,
                type,
                Instant.parse(occurredAt),
                postings.map { LedgerPosting(it.accountId, AssetId(it.assetId), it.side, Amount(it.amount)) },
            )

        companion object {
            fun from(transaction: LedgerTransaction): StoredLedgerTransaction =
                StoredLedgerTransaction(
                    transaction.ledgerTransactionId,
                    transaction.sourceEventId,
                    transaction.transactionType,
                    transaction.occurredAt.toString(),
                    transaction.postings.map { StoredLedgerPosting(it.accountId, it.assetId.value, it.side, it.amount.value) },
                )
        }
    }

    private data class StoredLedgerPosting(
        val accountId: String,
        val assetId: String,
        val side: LedgerPostingSide,
        val amount: Long,
    )

    private data class SettlementWrite(
        val header: Map<String, Any>,
        val postings: List<LedgerPosting>,
    )

    private fun insertSettlements(settlements: List<SettlementWrite>) {
        if (settlements.isEmpty()) return
        val insertedTransactions =
            jdbc.batchUpdate(
                """
                insert into order_query.settlement_transaction
                    (namespace, market_id, result_sequence, settlement_id, source_event_id, engine_sequence,
                     maker_order_id, taker_order_id, maker_user_id, taker_user_id, taker_side, base_asset_id,
                     quote_asset_id, price, quantity, maker_fee, taker_fee, occurred_at)
                values (:namespace, :market, :resultSequence, :settlementId, :sourceEventId, :engineSequence,
                        :makerOrderId, :takerOrderId, :makerUserId, :takerUserId, :takerSide, :baseAssetId,
                        :quoteAssetId, :price, :quantity, :makerFee, :takerFee, :occurredAt)
                """.trimIndent(),
                settlements.map { it.header }.toTypedArray(),
            )
        check(insertedTransactions.size == settlements.size && insertedTransactions.all { it == 1 || it == Statement.SUCCESS_NO_INFO })

        val postingRows =
            settlements.flatMap { (header, postings) ->
                val settlementId = header.getValue("settlementId")
                postings.mapIndexed { index, posting ->
                    parameters +
                        mapOf(
                            "settlementId" to settlementId,
                            "postingSequence" to index + 1,
                            "accountId" to posting.accountId,
                            "assetId" to posting.assetId.value,
                            "side" to posting.side.name,
                            "amount" to posting.amount.value,
                        )
                }
            }
        val insertedPostings =
            jdbc.batchUpdate(
                """
                insert into order_query.settlement_posting (namespace, settlement_id, posting_sequence, account_id, asset_id, side, amount)
                values (:namespace, :settlementId, :postingSequence, :accountId, :assetId, :side, :amount)
                """.trimIndent(),
                postingRows.toTypedArray(),
            )
        check(insertedPostings.size == postingRows.size && insertedPostings.all { it == 1 || it == Statement.SUCCESS_NO_INFO })
    }

    private fun requireStoredSettlement(
        header: Map<String, Any>,
        postings: List<LedgerPosting>,
    ) {
        val sameHeader =
            jdbc.queryForObject(
                """
                select exists (
                    select 1 from order_query.settlement_transaction
                    where namespace = :namespace and settlement_id = :settlementId and market_id = :market
                        and result_sequence = :resultSequence and source_event_id = :sourceEventId
                        and engine_sequence = :engineSequence and maker_order_id = :makerOrderId and taker_order_id = :takerOrderId
                        and maker_user_id = :makerUserId and taker_user_id = :takerUserId and taker_side = :takerSide
                        and base_asset_id = :baseAssetId and quote_asset_id = :quoteAssetId and price = :price and quantity = :quantity
                        and maker_fee = :makerFee and taker_fee = :takerFee and occurred_at = :occurredAt
                )
                """.trimIndent(),
                header,
                Boolean::class.java,
            )
        if (sameHeader != true) throw OrderQueryWriteConflictException("settlement ${header["settlementId"]} has different content")
        val storedPostings =
            jdbc.query(
                """
                select posting_sequence, account_id, asset_id, side, amount from order_query.settlement_posting
                where namespace = :namespace and settlement_id = :settlementId order by posting_sequence
                """.trimIndent(),
                header,
            ) { row, index ->
                if (row.getInt("posting_sequence") != index + 1) {
                    throw OrderQueryInconsistentException("stored settlement posting positions are not contiguous")
                }
                LedgerPosting(
                    accountId = row.getString("account_id"),
                    assetId = AssetId(row.getString("asset_id")),
                    side = LedgerPostingSide.valueOf(row.getString("side")),
                    amount = Amount(row.getLong("amount")),
                )
            }
        if (postings != storedPostings) {
            throw OrderQueryWriteConflictException("settlement ${header["settlementId"]} has different postings")
        }
    }

    override fun suspendProjection() {
        query.suspendSourceReads()
        query.withTransaction {
            if (query.lockedProgress().lifecycle != OrderQueryLifecycle.BLOCKED) {
                query.transitionLifecycle(OrderQueryLifecycle.INITIALIZING)
            }
        }
    }

    override fun block(reason: String) {
        query.blockSourceReads()
        query.withTransaction {
            query.lockedProgress()
            query.transitionLifecycle(OrderQueryLifecycle.BLOCKED)
            jdbc.update(
                "update order_query.feed_consumer set blocked_reason = :reason where namespace = :namespace",
                parameters + ("reason" to reason.take(256)),
            )
        }
    }

    private fun <T> applySourcePage(
        facts: List<Pair<T, ByteArray>>,
        write: (T, ByteArray) -> Long,
    ) {
        require(facts.size in 1..MAX_SOURCE_PAGE_ENTRIES)
        require(facts.sumOf { it.second.size.toLong() } <= MAX_SOURCE_PAGE_BYTES)
        guarded {
            query.withTransaction {
                for ((fact, payload) in facts) write(fact, payload)
            }
        }
    }

    private fun applySource(
        kind: String,
        key: String,
        sequence: Long,
        payload: ByteArray,
        projected: Boolean,
        apply: (OrderQueryFeedProgress) -> Long,
    ): Long {
        require(payload.isNotEmpty())
        val retainedPayload = payload.copyOf()
        val current = lockedProgress()
        val sourceParameters =
            parameters + mapOf("kind" to kind, "key" to key, "sequence" to sequence, "payload" to retainedPayload)
        val duplicate =
            jdbc
                .query(
                    """
                    select first_revision, canonical_payload = :payload as same_payload from order_query.source_receipt
                    where namespace = :namespace and source_kind = :kind and source_key = :key and source_sequence = :sequence
                    """.trimIndent(),
                    sourceParameters,
                ) { rows, _ -> rows.getLong("first_revision") to rows.getBoolean("same_payload") }
                .singleOrNull()
        if (duplicate != null) {
            val (firstRevision, samePayload) = duplicate
            require(samePayload) { "source receipt has different canonical content" }
            require(firstRevision in 1..current.appliedRevision)
            return firstRevision
        }
        require(current.lifecycle != OrderQueryLifecycle.BLOCKED)
        val revision = apply(current)
        val classification = if (projected) "PROJECTED" else "UNSUPPORTED_QUERY_MARKET"
        jdbc.update(
            """
            insert into order_query.source_receipt
                (namespace, source_kind, source_key, source_sequence, canonical_payload, classification, first_revision)
            values (:namespace, :kind, :key, :sequence, :payload, :classification, :revision)
            """.trimIndent(),
            sourceParameters + mapOf("classification" to classification, "revision" to revision),
        )
        if (kind == "ADMISSION") {
            jdbc.update(
                "update order_query.feed_consumer set admission_through = :sequence where namespace = :namespace",
                sourceParameters,
            )
        } else {
            jdbc.update(
                "update order_query.feed_stream set matching_through = :sequence where namespace = :namespace and market_id = :key",
                sourceParameters,
            )
        }
        return revision
    }

    private fun requireOrigin(origin: FundsOrderDispatch) {
        val market = origin.order.marketId.value
        val stream = streams[market]
        require(
            stream != null && origin.stream.fundsLineage == stream.fundsLineage &&
                origin.stream.matchingLineage == stream.matchingLineage && origin.stream.marketId == stream.marketId &&
                origin.stream.ownershipEpoch == stream.ownershipEpoch && origin.stream.configurationVersion == stream.configurationVersion,
        )
        require(origin.context == contexts[market] && origin.order.marketId == origin.stream.marketId)
        require(origin.admissionSequence > 0 && origin.marketAdmissionSequence > 0)
        require(origin.order.orderId == TradingIdentifiers.order(query.namespace.fundsLineage, origin.admissionSequence))
    }

    private fun admissionRecord(origin: FundsOrderDispatch): OrderQueryRecord =
        OrderQueryRecord(
            fundsLineage = query.namespace.fundsLineage,
            marketId = origin.order.marketId.value,
            userId = origin.order.userId.value,
            side = origin.order.side,
            orderType = origin.order.orderType,
            timeInForce = origin.order.timeInForce,
            price = origin.order.price?.value,
            initialQuantity = origin.order.quantity?.value,
            admissionSequence = origin.admissionSequence,
            marketAdmissionSequence = origin.marketAdmissionSequence,
            filledQuantity = 0,
            remainingQuantity = null,
            cancelledQuantity = 0,
            notExecutedQuantity = 0,
            state = OrderQueryOrderState.MATCHING_PENDING,
            quoteBudget = origin.order.quoteBudget?.value,
            expiresAtEpochMillis = origin.order.expiresAtEpochMillis,
        )

    private fun project(
        effect: MatchingOrderEffect,
        result: MatchingResultEnvelope,
        financial: Long,
    ): OrderQueryRecord {
        val origin = admissionRecord(effect.origin)
        val previous =
            query.findRecord(origin.marketId, origin.orderId) ?: throw OrderQueryOriginsPendingException(origin.admissionSequence)
        val originWithPreviousState =
            origin.copy(
                filledQuantity = previous.filledQuantity,
                remainingQuantity = previous.remainingQuantity,
                cancelledQuantity = previous.cancelledQuantity,
                notExecutedQuantity = previous.notExecutedQuantity,
                state = previous.state,
                resultStream = previous.resultStream,
                lastAffectedResultSequence = previous.lastAffectedResultSequence,
                financialThrough = previous.financialThrough,
                executedQuoteAmount = previous.executedQuoteAmount,
                actualFee = previous.actualFee,
                unusedQuoteBudget = previous.unusedQuoteBudget,
                terminationReason = previous.terminationReason,
                referencePrice = previous.referencePrice,
            )
        originWithPreviousState.requireSuccessorOf(previous)
        if (effect.disposition == MatchingOrderDisposition.MARKET_TERMINATED) {
            val termination = result.events.last() as MarketOrderTerminated
            require(result.outcome == MatchingOutcome.MATCHED && origin.orderType == OrderType.MARKET)
            require(termination.orderId == effect.orderId && termination.userId == effect.userId && termination.side == effect.side)
            require(effect.beforeQuantity?.value == origin.initialQuantity && effect.afterQuantity == termination.remainingQuantity)
            val sellCompleted = effect.side == Side.SELL && termination.remainingQuantity?.isZero() == true
            return origin.copy(
                filledQuantity = termination.executedQuantity.value,
                remainingQuantity = if (effect.side == Side.BUY) null else 0L,
                cancelledQuantity = termination.remainingQuantity?.value ?: 0L,
                state = if (sellCompleted) OrderQueryOrderState.FILLED else OrderQueryOrderState.TERMINATED,
                resultStream = result.stream,
                lastAffectedResultSequence = result.resultSequence,
                financialThrough = maxOf(financial, previous.financialThrough ?: 0),
                executedQuoteAmount = termination.executedQuoteAmount.value,
                actualFee = termination.actualFee.value,
                unusedQuoteBudget = termination.unusedQuoteBudget?.value,
                terminationReason = termination.reason,
                referencePrice = termination.referencePrice?.value,
            )
        }
        if (effect.disposition == MatchingOrderDisposition.NOT_EXECUTED && origin.orderType == OrderType.MARKET) {
            require(result.outcome == MatchingOutcome.NOT_EXECUTED)
            require(effect.beforeQuantity?.value == origin.initialQuantity && effect.afterQuantity == effect.beforeQuantity)
            return origin.copy(
                remainingQuantity = if (origin.side == Side.BUY) null else 0L,
                notExecutedQuantity = origin.initialQuantity ?: 0L,
                state = OrderQueryOrderState.NOT_EXECUTED,
                resultStream = result.stream,
                lastAffectedResultSequence = result.resultSequence,
                financialThrough = maxOf(financial, previous.financialThrough ?: 0),
                executedQuoteAmount = 0,
                actualFee = 0,
                unusedQuoteBudget = origin.quoteBudget,
            )
        }
        val beforeQuantity = requireNotNull(effect.beforeQuantity).value
        val afterQuantity = requireNotNull(effect.afterQuantity).value
        require(beforeQuantity == (previous.remainingQuantity ?: previous.initialQuantity) && afterQuantity in 0..beforeQuantity)
        val filled: Long
        val remaining: Long
        val cancelled: Long
        val notExecuted: Long
        val state: OrderQueryOrderState
        when (effect.disposition) {
            MatchingOrderDisposition.CANCELLED, MatchingOrderDisposition.EXPIRED -> {
                val expired = effect.disposition == MatchingOrderDisposition.EXPIRED
                val expectedOutcome = if (expired) MatchingOutcome.EXPIRED else MatchingOutcome.CANCELLED
                require(result.outcome == expectedOutcome && afterQuantity == 0L)
                if (expired) {
                    require(previous.state == OrderQueryOrderState.RESTING || previous.state == OrderQueryOrderState.PARTIALLY_FILLED)
                    require(requireNotNull(result.expiredAtEpochMillis) >= requireNotNull(origin.expiresAtEpochMillis))
                }
                filled = previous.filledQuantity
                remaining = 0
                cancelled = beforeQuantity
                notExecuted = 0
                state = if (expired) OrderQueryOrderState.EXPIRED else OrderQueryOrderState.CANCELLED
            }

            MatchingOrderDisposition.NOT_EXECUTED -> {
                require(
                    result.outcome == MatchingOutcome.NOT_EXECUTED &&
                        beforeQuantity == origin.initialQuantity && beforeQuantity == afterQuantity,
                )
                filled = 0
                remaining = 0
                val expired = result.reason == MatchingNotExecutedReason.EXPIRED
                if (expired) require(requireNotNull(result.expiredAtEpochMillis) >= requireNotNull(origin.expiresAtEpochMillis))
                cancelled = if (expired) beforeQuantity else 0L
                notExecuted = if (expired) 0L else beforeQuantity
                state = if (expired) OrderQueryOrderState.EXPIRED else OrderQueryOrderState.NOT_EXECUTED
            }

            MatchingOrderDisposition.RESTING, MatchingOrderDisposition.TERMINAL -> {
                require(result.outcome == MatchingOutcome.MATCHED)
                require((effect.disposition == MatchingOrderDisposition.TERMINAL) == (afterQuantity == 0L))
                filled = Math.addExact(previous.filledQuantity, Math.subtractExact(beforeQuantity, afterQuantity))
                remaining = afterQuantity
                cancelled = 0
                notExecuted = 0
                state =
                    when {
                        afterQuantity == 0L -> OrderQueryOrderState.FILLED
                        filled > 0L -> OrderQueryOrderState.PARTIALLY_FILLED
                        else -> OrderQueryOrderState.RESTING
                    }
            }

            MatchingOrderDisposition.IOC_TERMINATED, MatchingOrderDisposition.FOK_TERMINATED -> {
                val termination = result.events.last() as LimitOrderTerminated
                val timeInForce =
                    if (effect.disposition == MatchingOrderDisposition.FOK_TERMINATED) TimeInForce.FOK else TimeInForce.IOC
                require(
                    result.outcome == MatchingOutcome.MATCHED && origin.orderType == OrderType.LIMIT &&
                        origin.timeInForce == timeInForce && termination.timeInForce == timeInForce &&
                        previous.state == OrderQueryOrderState.MATCHING_PENDING,
                )
                require(termination.orderId == effect.orderId && beforeQuantity == origin.initialQuantity)
                require(afterQuantity == termination.cancelledQuantity.value)
                filled = termination.filledQuantity.value
                cancelled = termination.cancelledQuantity.value
                require(filled == beforeQuantity - cancelled)
                remaining = 0
                notExecuted = 0
                state = if (cancelled == 0L) OrderQueryOrderState.FILLED else OrderQueryOrderState.TERMINATED
            }

            MatchingOrderDisposition.MARKET_TERMINATED -> {
                error("market termination was projected above")
            }
        }
        return origin.copy(
            filledQuantity = filled,
            remainingQuantity = remaining,
            cancelledQuantity = cancelled,
            notExecutedQuantity = notExecuted,
            state = state,
            resultStream = result.stream,
            lastAffectedResultSequence = result.resultSequence,
            financialThrough = maxOf(financial, previous.financialThrough ?: 0),
        )
    }

    private fun lockedProgress(): OrderQueryFeedProgress {
        check(::consumerId.isInitialized) { "query source consumer is not initialized" }
        val progress = query.lockedProgress()
        val consumer = consumer()
        require(consumer.id == consumerId) { "query consumer identity changed" }
        val streamCursors =
            jdbc.query(
                """
                select market_id, matching_through, financial_through, settlement_through
                from order_query.feed_stream where namespace = :namespace
                """.trimIndent(),
                parameters,
            ) { row, _ ->
                StreamCursor(
                    market = row.getString("market_id"),
                    matching = row.getLong("matching_through"),
                    financial = row.getLong("financial_through"),
                    settlement = row.getLong("settlement_through"),
                )
            }
        require(streamCursors.map { it.market }.toSet() == streams.keys)
        require(consumer.admission == progress.coveredAdmissionSequence)
        return OrderQueryFeedProgress(
            consumerId = consumerId,
            admissionThrough = consumer.admission,
            matchingThrough = streamCursors.associate { it.market to it.matching },
            financialThrough = streamCursors.associate { it.market to it.financial },
            lifecycle = progress.lifecycle,
            appliedRevision = progress.appliedRevision,
            settlementThrough = if (settlementEnabled) streamCursors.associate { it.market to it.settlement } else emptyMap(),
        )
    }

    private fun consumer(): Consumer =
        jdbc
            .query(
                "select * from order_query.feed_consumer where namespace = :namespace",
                parameters,
            ) { row, _ ->
                Consumer(
                    id = row.getString("consumer_id"),
                    admission = row.getLong("admission_through"),
                    sourcesVerified = row.getBoolean("initial_sources_verified"),
                    bootstrapComplete = row.getBoolean("bootstrap_complete"),
                )
            }.singleOrNull() ?: throw OrderQueryInconsistentException("stored source consumer is missing")

    private fun requireBounds(
        bounds: OrderQuerySourceBounds,
        cursor: Long,
        beforeRead: Long,
    ) {
        require(bounds.retiredThrough <= cursor && beforeRead <= bounds.issued) { "source prefix is missing or regressed" }
    }

    private fun <T> guarded(action: () -> T): T =
        try {
            action()
        } catch (failure: OrderQueryWriteConflictException) {
            persistBlockOrSuppress(failure, "source content or identity conflict")
            throw failure
        } catch (failure: OrderQueryInconsistentException) {
            persistBlockOrSuppress(failure, "stored source state is inconsistent")
            throw failure
        }

    private fun persistBlockOrSuppress(
        failure: Exception,
        reason: String,
    ) {
        try {
            block(reason)
        } catch (unavailable: Exception) {
            failure.addSuppressed(unavailable)
        }
    }

    private data class Consumer(
        val id: String,
        val admission: Long,
        val sourcesVerified: Boolean,
        val bootstrapComplete: Boolean,
    )

    private data class StreamCursor(
        val market: String,
        val matching: Long,
        val financial: Long,
        val settlement: Long,
    )
}
