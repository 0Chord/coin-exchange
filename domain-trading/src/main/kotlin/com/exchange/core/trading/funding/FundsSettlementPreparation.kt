package com.exchange.core.trading.funding

import com.exchange.core.common.AssetId
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.settlement.NoFills
import com.exchange.core.settlement.OrderSettlementCalculator
import com.exchange.core.settlement.OrderSettlementCandidate
import com.exchange.core.trading.funding.state.BoundedMarketProgress
import com.exchange.core.trading.funding.state.BoundedTradingData
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.funding.state.FundsBalanceValidation
import com.exchange.core.trading.funding.state.FundsResultReceipt
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.math.BigInteger
import java.time.Instant

internal class FundsSettlementPreparation(
    private val session: FundingSession,
) {
    private val orders = FundsSettlementParticipants(session)
    private val recording = FundsSettlementRecording(session)

    fun prepare(
        result: MatchingResultEnvelope,
        current: BoundedTradingData,
        progress: BoundedMarketProgress,
        context: TradingMarketContext,
        appliedAt: Instant,
        settlementCalculator: OrderSettlementCalculator,
        atLogPosition: Long,
    ): FundsFinancialResultCandidate? {
        val currentResults = checkNotNull(session.results)
        val tradeCount = currentResults.requireResult(result)
        require(result.engineSequenceBefore == currentResults.engine(result.stream.marketId)) { "result engine boundary differs" }
        val participants = orders.resolve(result, current, progress)
        val taker = participants.first()
        val directSingleFill =
            tradeCount == 1 && participants.size == 2 && participants[1].order.userId != taker.order.userId
        val calculation: FundsFillCalculation?
        val settlement: OrderSettlementCandidate
        if (tradeCount == 0 && result.events.lastOrNull() is OrderEnteredBook) {
            calculation = null
            current.settlementChecks.validateParticipantBalances(taker.order, taker.reservation, context)
            settlement = settlementCalculator.calculateForParticipants(taker.order, context.market, NoFills)
        } else {
            val ledgerMode = recording.ledgerMode(result, participants, directSingleFill, context)
            calculation = FundsFillCalculation(current, result, context, taker, participants, appliedAt, settlementCalculator, ledgerMode)
            settlement = calculation.settle(tradeCount, directSingleFill)
        }
        val releaseTransaction = calculation?.releaseTransaction
        orders.validateChanges(result, settlement, participants, directSingleFill)
        if (!directSingleFill) current.settlementChecks.validateSettlementCurrent(settlement)
        val fee = validateFeeRevenue(current.settlementChecks, settlement, context.market.quoteAssetId)
        val settlementFact = recording.settlementFact(result, settlement, releaseTransaction)
        if (settlementFact != null && session.querySettlements?.canRecord(result.stream.marketId, settlementFact.canonicalBytes) == false) {
            return null
        }
        val ledgerTransactions = recording.transactions(settlement, releaseTransaction)
        val ledger = session.ledger
        val ledgerBatch =
            if (ledger != null && ledgerTransactions.isNotEmpty()) {
                ledger.prepare(atLogPosition, ledgerTransactions) ?: return null
            } else {
                null
            }
        val receipt = FundsResultReceipt(result, appliedAt)
        return FundsFinancialResultCandidate(
            taker,
            participants,
            settlement,
            directSingleFill,
            fee,
            receipt,
            settlementFact,
            ledgerBatch,
            ledgerTransactions,
            settlement.singleFillProof?.deferredLedger,
        )
    }

    private fun validateFeeRevenue(
        checks: FundsBalanceValidation,
        settlement: OrderSettlementCandidate,
        feeAsset: AssetId,
    ): BigInteger? {
        val provedFee = settlement.singleFillProof?.fee
        val fee =
            if (provedFee == null) {
                checks.prepareFeeRevenue(settlement, feeAsset)
            } else {
                checks.provedFeeRevenue(feeAsset, provedFee)
            }
        checks.validateResultConservation(settlement, feeAsset, fee, provedFee)
        return fee
    }
}
