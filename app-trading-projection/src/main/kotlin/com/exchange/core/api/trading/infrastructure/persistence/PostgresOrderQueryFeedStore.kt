package com.exchange.core.api.trading.infrastructure.persistence

import com.exchange.core.api.trading.application.model.feed.ArchiveWritePosition
import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.model.feed.OrderQueryMarketActivation
import com.exchange.core.api.trading.application.model.feed.OrderQuerySourceBounds
import com.exchange.core.api.trading.application.port.MarketCatalogPublicationGuard
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.feed.CatalogPublication
import com.exchange.core.api.trading.infrastructure.persistence.feed.FeedRegistration
import com.exchange.core.api.trading.infrastructure.persistence.feed.FinancialProgressWriter
import com.exchange.core.api.trading.infrastructure.persistence.feed.OrderFeedSession
import com.exchange.core.api.trading.infrastructure.persistence.feed.OrderSourceWriter
import com.exchange.core.api.trading.infrastructure.persistence.feed.SettlementWriter
import com.exchange.core.api.trading.infrastructure.persistence.ledger.FundsLedgerJournal
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.reconciliation.LedgerReconciliationReport
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.ledger.reconciliation.ReservationHold
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.topology.TradingMarketContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

/** 같은 namespace의 접수, 매칭, 정산 및 원장 기록을 공통 잠금으로 직렬화한다. */
class PostgresOrderQueryFeedStore(
    query: PostgresOrderQueryStore,
    jdbc: NamedParameterJdbcTemplate,
) : OrderQueryFeedStore,
    MarketCatalogPublicationGuard {
    private val mapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
    private val session = OrderFeedSession(query.database, jdbc)
    private val catalog = CatalogPublication(session)
    private val registration = FeedRegistration(session, catalog, mapper)
    private val sources = OrderSourceWriter(session)
    private val financialProgress = FinancialProgressWriter(session)
    private val settlements = SettlementWriter(session)
    internal val ledger = FundsLedgerJournal(query.database, jdbc, mapper)

    override fun initialize(
        consumerId: String,
        streams: Map<String, MatchingResultStream>,
        contexts: Map<String, TradingMarketContext>,
        sourceIdentity: String?,
        settlementEnabled: Boolean,
        activation: OrderQueryMarketActivation?,
    ) = registration.initialize(consumerId, streams, contexts, sourceIdentity, settlementEnabled, activation)

    override fun progress(): OrderQueryFeedProgress = session.progress()

    override fun publishCatalogIfCurrent(
        sourceIdentity: String,
        markets: Set<String>,
        assetScales: Map<String, Int>,
        publish: () -> Unit,
    ) = catalog.publishCatalogIfCurrent(sourceIdentity, markets, assetScales, publish)

    fun verifyActivationAssetScales(
        sourceIdentities: Set<String>,
        requiredPreviousAssets: Set<String>,
        candidateScales: Map<String, Int>,
    ) = catalog.verifyActivationAssetScales(sourceIdentities, requiredPreviousAssets, candidateScales)

    override fun verifySources(
        admission: OrderQuerySourceBounds,
        matching: Map<String, OrderQuerySourceBounds>,
        financial: Map<String, Long>,
        expectedBeforeRead: OrderQueryFeedProgress?,
        expected: ArchiveWritePosition?,
    ): OrderQueryFeedProgress = session.verifySources(admission, matching, financial, expectedBeforeRead, expected)

    override fun applyAdmission(
        fact: FundsOrderDispatch,
        canonicalPayload: ByteArray,
    ): Long = sources.applyAdmission(fact, canonicalPayload)

    override fun applyAdmissionPage(
        facts: List<Pair<FundsOrderDispatch, ByteArray>>,
        expected: ArchiveWritePosition?,
    ) = sources.applyAdmissionPage(facts, expected)

    override fun applyMatching(
        fact: MatchingResultEnvelope,
        canonicalPayload: ByteArray,
    ): Long = sources.applyMatching(fact, canonicalPayload)

    override fun applyMatchingPage(
        facts: List<Pair<MatchingResultEnvelope, ByteArray>>,
        expected: ArchiveWritePosition?,
    ) = sources.applyMatchingPage(facts, expected)

    override fun applyFinancial(watermark: MatchingFundsSettledAck): Long = financialProgress.applyFinancial(watermark)

    override fun applyFinancialPage(
        firstSequence: Long,
        watermark: MatchingFundsSettledAck,
        expected: ArchiveWritePosition?,
    ): Long = financialProgress.applyFinancialPage(firstSequence, watermark, expected)

    override fun applySettlement(fact: SettlementFact): Long = settlements.applySettlement(fact)

    override fun applySettlementPage(
        facts: List<SettlementFact>,
        expected: ArchiveWritePosition?,
    ): Long = settlements.applySettlementPage(facts, expected)

    override fun ledgerThrough(): Long = ledger.ledgerThrough()

    override fun verifyLedgerPrefix(through: Long) = ledger.verifyLedgerPrefix(through)

    override fun applyLedgerPage(batches: List<FundsLedgerBatch>): Long = ledger.applyLedgerPage(batches)

    override fun applyArchiveLedgerPage(
        batches: List<FundsLedgerBatch>,
        expected: ArchiveWritePosition?,
    ): Long = ledger.applyArchiveLedgerPage(batches, expected)

    override fun reconcileLedger(
        scope: LedgerReconciliationScope,
        logPosition: Long,
        ledger: FundsLedgerProgress,
        balances: List<Balance>,
        reservations: List<ReservationHold>,
        onReadProgress: () -> Unit,
    ): LedgerReconciliationReport = this.ledger.reconcileLedger(scope, logPosition, ledger, balances, reservations, onReadProgress)

    override fun suspendProjection() = session.suspendProjection()

    override fun block(reason: String) = session.block(reason)
}
