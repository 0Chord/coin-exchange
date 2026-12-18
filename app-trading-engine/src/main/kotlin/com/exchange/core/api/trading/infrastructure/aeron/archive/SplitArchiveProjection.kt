package com.exchange.core.api.trading.infrastructure.aeron.archive

import com.exchange.core.api.trading.infrastructure.aeron.cluster.FundsArchiveCapture
import com.exchange.core.api.trading.infrastructure.aeron.cluster.SplitTradingClusterAdapter
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQueryRecovery
import com.exchange.core.common.MarketId
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.topology.TradingServiceRole

/** 조회 전용 상태에서 확정 명령을 적용하고 그 프레임이 새로 만든 사실만 돌려준다. */
class SplitArchiveProjection(
    role: TradingServiceRole,
    configuration: SplitTradingConfiguration,
    captureRecoveryFacts: Boolean = false,
    private val captureOrderQueryFacts: Boolean = true,
) {
    private val admissions = ArrayList<FundsOrderDispatch>()
    private val matching = ArrayList<MatchingResultEnvelope>()
    private val settlements = ArrayList<ArchiveSettlement>()
    private val ledger = ArrayList<FundsLedgerBatch>()
    private val cancellations = ArrayList<FundsOrderDispatch>()
    private val appliedResults = ArrayList<MatchingResultEnvelope>()
    private var ledgerSequence = 0L
    private var ledgerDigest = FundsLedgerBatch.GENESIS_DIGEST
    private val service: SplitTradingClusterAdapter

    val isReady: Boolean get() = service.tradingReady
    val activeConfigurationVersion: Long? get() = service.activeConfigurationVersion
    val hasLockedExpansion: Boolean get() = service.preparedConfiguration != null

    init {
        require(configuration.archiveQueryEnabled && configuration.queryRetention == null)
        require(captureOrderQueryFacts || (role == TradingServiceRole.FUNDS && !captureRecoveryFacts))
        val fundsFacts =
            if (role == TradingServiceRole.FUNDS) {
                object : FundsArchiveFacts {
                    override val capturesOrderQueryFacts = captureOrderQueryFacts

                    override fun admission(fact: FundsOrderDispatch) {
                        if (captureOrderQueryFacts) admissions.add(fact)
                    }

                    override fun settlement(
                        fact: SettlementFact,
                        position: Long,
                        transactions: List<LedgerTransaction>,
                    ) {
                        if (transactions.isNotEmpty()) ledger(position, transactions)
                        if (captureOrderQueryFacts) settlements.add(ArchiveSettlement(fact, ledgerThrough = ledgerSequence))
                    }

                    override fun cancellation(input: FundsOrderDispatch) {
                        if (captureRecoveryFacts) cancellations.add(input)
                    }

                    override fun appliedResult(result: MatchingResultEnvelope) {
                        if (captureRecoveryFacts) appliedResults.add(result)
                    }

                    override fun ledger(
                        position: Long,
                        transactions: List<LedgerTransaction>,
                    ) {
                        val sequence = Math.addExact(ledgerSequence, 1)
                        val batch = FundsLedgerBatch(configuration.fundsLineage, sequence, position, transactions)
                        ledger.add(batch)
                        if (captureRecoveryFacts) ledgerDigest = batch.digestAfter(ledgerDigest)
                        ledgerSequence = sequence
                    }
                }
            } else {
                null
            }
        service =
            SplitTradingClusterAdapter(
                role,
                configuration,
                resultDeliveryEnabled = true,
                fundsCapture = fundsFacts?.let(FundsArchiveCapture::archiveOnly),
                onMatchingArchiveResult = if (role == TradingServiceRole.MATCHING) ({ matching.add(it) }) else null,
            )
    }

    fun recoveryState(offset: Int): OrderQueryRecovery = service.archiveRecoveryState(offset)

    fun recoveryLedger(): FundsLedgerProgress = FundsLedgerProgress(ledgerSequence, 0L, true, ledgerDigest)

    fun retiredThrough(marketId: MarketId): Long = service.archiveRetiredThrough(marketId)

    fun applyLedger(frame: RecordedApplicationFrame): List<FundsLedgerBatch> {
        check(!captureOrderQueryFacts)
        replay(frame)
        return ledger.toList().also { ledger.clear() }
    }

    fun apply(frame: RecordedApplicationFrame): ArchiveProjectionFacts {
        check(captureOrderQueryFacts)
        replay(frame)
        val facts =
            ArchiveProjectionFacts(
                admissions = admissions.toList(),
                matching = matching.toList(),
                settlements = settlements.toList(),
                ledger = ledger.toList(),
                cancellations = cancellations.toList(),
                appliedResults = appliedResults.toList(),
            )
        admissions.clear()
        matching.clear()
        settlements.clear()
        ledger.clear()
        cancellations.clear()
        appliedResults.clear()
        return facts
    }

    private fun replay(frame: RecordedApplicationFrame) {
        if (!service.started) service.startArchiveReplay()
        service.replayArchiveInput(frame)
    }
}
