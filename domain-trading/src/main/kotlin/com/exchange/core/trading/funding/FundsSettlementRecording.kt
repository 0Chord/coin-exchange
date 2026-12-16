package com.exchange.core.trading.funding

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.TimeInForce
import com.exchange.core.settlement.OrderSettlementCandidate
import com.exchange.core.settlement.SingleFillLedgerMode
import com.exchange.core.trading.funding.state.BoundedLiveOrder
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.SettledTrade
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.topology.TradingMarketContext

internal class FundsSettlementRecording(
    private val session: FundingSession,
) {
    fun ledgerMode(
        result: MatchingResultEnvelope,
        participants: List<BoundedLiveOrder>,
        directSingleFill: Boolean,
        context: TradingMarketContext,
    ): SingleFillLedgerMode {
        val version = checkNotNull(session.dispatchConfiguration).inputContractVersion
        if (version != 2 || session.ledger != null || session.querySettlements != null) return SingleFillLedgerMode.MATERIALIZE
        val archive = session.archiveFacts ?: return SingleFillLedgerMode.VERIFY_FEE
        if (!archive.defersSingleFillLedger || archive.capturesOrderQueryFacts || !directSingleFill) return SingleFillLedgerMode.MATERIALIZE
        val trade = result.events.singleOrNull() as? TradeExecuted ?: return SingleFillLedgerMode.MATERIALIZE
        if (!isGtcLimit(participants[0]) || !isGtcLimit(participants[1])) return SingleFillLedgerMode.MATERIALIZE
        return if (SettlementFact.canProveSingleFillWithoutMaterializing(result, trade, context.market)) {
            SingleFillLedgerMode.DEFER
        } else {
            SingleFillLedgerMode.MATERIALIZE
        }
    }

    private fun isGtcLimit(live: BoundedLiveOrder): Boolean =
        live.order.orderType == OrderType.LIMIT && live.order.timeInForce == TimeInForce.GTC

    fun settlementFact(
        result: MatchingResultEnvelope,
        settlement: OrderSettlementCandidate,
        release: LedgerTransaction?,
    ): SettlementFact? {
        val archive = session.archiveFacts
        val queries = session.querySettlements
        if (settlement.singleFillProof?.deferredLedger != null) {
            check(release == null && session.ledger == null && queries == null)
            return null
        }
        if (queries == null && archive == null) return null
        if (queries == null && archive?.capturesOrderQueryFacts == false &&
            settlement.settlements.size == 1 && result.events.size == 1
        ) {
            SettlementFact.validateSingleFill(result, result.events[0] as TradeExecuted, settlement.settlements[0].transaction)
            return null
        }
        val fills =
            settlement.settlements.mapIndexed { index, fill ->
                val trade = result.events[index] as TradeExecuted
                SettledTrade(trade, fill.transaction, fill.makerPlan.actualFeeAmount, fill.takerPlan.actualFeeAmount)
            }
        return SettlementFact(result.stream, result.resultSequence, fills)
    }

    fun transactions(
        settlement: OrderSettlementCandidate,
        release: LedgerTransaction?,
    ): List<LedgerTransaction> {
        if (session.ledger == null && session.archiveFacts == null) return emptyList()
        val fills = settlement.settlements
        if (fills.isEmpty()) return listOfNotNull(release)
        if (release == null && fills.size == 1) return java.util.List.of(fills.first().transaction)
        val transactions = fills.mapTo(ArrayList(fills.size + if (release == null) 0 else 1)) { it.transaction }
        if (release != null) transactions.add(release)
        return transactions
    }
}
