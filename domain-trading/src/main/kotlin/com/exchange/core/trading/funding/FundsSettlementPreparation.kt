package com.exchange.core.trading.funding

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.TimeInForce
import com.exchange.core.settlement.NoFills
import com.exchange.core.settlement.OrderSettlementCalculator
import com.exchange.core.settlement.OrderSettlementCandidate
import com.exchange.core.settlement.SingleFillLedgerMode
import com.exchange.core.trading.funding.state.BoundedLiveOrder
import com.exchange.core.trading.funding.state.BoundedMarketProgress
import com.exchange.core.trading.funding.state.BoundedTradingData
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.funding.state.FundsResultReceipt
import com.exchange.core.trading.funding.state.requireFundsOriginal
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.SettledTrade
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.time.Instant

internal class FundsSettlementPreparation(
    private val session: FundingSession,
) {
    fun prepare(
        result: MatchingResultEnvelope,
        current: BoundedTradingData,
        progress: BoundedMarketProgress,
        context: TradingMarketContext,
        appliedAt: Instant,
        settlementCalculator: OrderSettlementCalculator,
        atLogPosition: Long,
    ): FundsFinancialResultCandidate? {
        val configuration = checkNotNull(session.dispatchConfiguration)
        val currentResults = checkNotNull(session.results)
        val archiveFacts = session.archiveFacts
        val ledger = session.ledger
        val querySettlements = session.querySettlements
        val tradeCount = currentResults.requireResult(result)
        require(result.engineSequenceBefore == currentResults.engine(result.stream.marketId)) { "result engine boundary differs" }
        val taker = requireNotNull(progress.pending.firstOrNull()) { "result has no pending financial order" }
        require(
            taker.admissionSequence == result.input.admissionSequence &&
                taker.marketAdmissionSequence == result.input.marketAdmissionSequence,
        )
        val participants = validatedParticipants(result, current, taker, configuration)
        val directSingleFill =
            tradeCount == 1 && participants.size == 2 && participants[1].order.userId != taker.order.userId
        val lastEvent = result.events.lastOrNull()
        val canUseSingleFillFeeProof = configuration.inputContractVersion == 2 && ledger == null && querySettlements == null
        val deferSingleFill =
            canUseSingleFillFeeProof &&
                archiveFacts?.let { it.defersSingleFillLedger && !it.capturesOrderQueryFacts } == true &&
                directSingleFill && result.events.size == 1 && lastEvent is TradeExecuted &&
                taker.order.orderType == OrderType.LIMIT && taker.order.timeInForce == TimeInForce.GTC &&
                participants[1].order.orderType == OrderType.LIMIT && participants[1].order.timeInForce == TimeInForce.GTC &&
                SettlementFact.canProveSingleFillWithoutMaterializing(result, lastEvent, context.market)
        val calculation: FundsFillCalculation?
        val settlement: OrderSettlementCandidate
        if (tradeCount == 0 && lastEvent is OrderEnteredBook) {
            calculation = null
            current.settlementChecks.validateParticipantBalances(taker.order, taker.reservation, context)
            settlement = settlementCalculator.calculateForParticipants(taker.order, context.market, NoFills)
        } else {
            val ledgerMode =
                when {
                    deferSingleFill -> SingleFillLedgerMode.DEFER
                    canUseSingleFillFeeProof && archiveFacts == null -> SingleFillLedgerMode.VERIFY_FEE
                    else -> SingleFillLedgerMode.MATERIALIZE
                }
            calculation = FundsFillCalculation(current, result, context, taker, participants, appliedAt, settlementCalculator, ledgerMode)
            settlement = calculation.settle(tradeCount, directSingleFill)
        }
        val releaseTransaction = calculation?.releaseTransaction
        val provedLedger = settlement.singleFillProof?.deferredLedger
        validateEffects(result, settlement, participants, directSingleFill)
        if (!directSingleFill) current.settlementChecks.validateSettlementCurrent(settlement)
        val feeAsset = context.market.quoteAssetId
        val provedFee = settlement.singleFillProof?.fee
        val fee =
            if (provedFee == null) {
                current.settlementChecks.prepareFeeRevenue(settlement, feeAsset)
            } else {
                current.settlementChecks.provedFeeRevenue(feeAsset, provedFee)
            }
        current.settlementChecks.validateResultConservation(settlement, feeAsset, fee, provedFee)
        val settlementFact =
            if (provedLedger != null) {
                check(releaseTransaction == null && ledger == null && querySettlements == null)
                null
            } else if (querySettlements == null && archiveFacts?.capturesOrderQueryFacts == false &&
                settlement.settlements.size == 1 && result.events.size == 1
            ) {
                SettlementFact.validateSingleFill(result, result.events[0] as TradeExecuted, settlement.settlements[0].transaction)
                null
            } else if (querySettlements != null || archiveFacts != null) {
                val fact = settlementFact(result, settlement)
                if (querySettlements?.canRecord(result.stream.marketId, fact.canonicalBytes) == false) {
                    return null
                }
                fact
            } else {
                null
            }
        val ledgerTransactions =
            if (ledger == null && archiveFacts == null) emptyList() else collectTransactions(settlement, releaseTransaction)
        val ledgerBatch =
            ledger?.let { journal ->
                if (ledgerTransactions.isEmpty()) {
                    null
                } else {
                    journal.prepare(atLogPosition, ledgerTransactions)
                        ?: return null
                }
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
            provedLedger,
        )
    }

    private fun collectTransactions(
        settlement: OrderSettlementCandidate,
        release: LedgerTransaction?,
    ): List<LedgerTransaction> {
        val fills = settlement.settlements
        if (fills.isEmpty()) return listOfNotNull(release)
        if (release == null && fills.size == 1) return java.util.List.of(fills.first().transaction)
        val transactions = fills.mapTo(ArrayList(fills.size + if (release == null) 0 else 1)) { it.transaction }
        if (release != null) transactions.add(release)
        return transactions
    }

    private fun validatedParticipants(
        result: MatchingResultEnvelope,
        current: BoundedTradingData,
        taker: BoundedLiveOrder,
        configuration: FundsDispatchConfiguration,
    ): List<BoundedLiveOrder> =
        result.effects.mapIndexed { index, effect ->
            val admissionSequence = effect.origin.admissionSequence
            val live = requireNotNull(current.liveBySequence[admissionSequence]) { "unknown financial order" }
            require(
                (index == 0 && live === taker && live.phase == LiveOrderPhase.PENDING) ||
                    (index > 0 && live.phase == LiveOrderPhase.RESTING),
            ) { "financial order phase differs" }
            requireFundsOriginal(effect.origin, live)
            if (configuration.inputContractVersion == 2) {
                require(session.approvalInputs[admissionSequence] == effect.origin)
            }
            require(effect.beforeQuantity == live.reservation.remainingQuantity) { "financial quantity differs" }
            live
        }

    private fun validateEffects(
        result: MatchingResultEnvelope,
        settlement: OrderSettlementCandidate,
        participants: List<BoundedLiveOrder>,
        directSingleFill: Boolean,
    ) {
        val reservationChanges = settlement.reservationChanges
        val changesByOrder =
            when {
                directSingleFill -> null
                reservationChanges.isEmpty() -> emptyMap()
                else -> reservationChanges.associateBy { it.next.orderId }
            }
        if (directSingleFill) check(reservationChanges.size == participants.size)
        for ((index, effect) in result.effects.withIndex()) {
            val currentReservation = participants[index].reservation
            val after =
                if (changesByOrder == null) {
                    val change = reservationChanges[1 - index]
                    check(change.previous === currentReservation)
                    change.next
                } else {
                    changesByOrder[effect.orderId]?.next ?: currentReservation
                }
            require(after.remainingQuantity == effect.afterQuantity)
            when (effect.disposition) {
                MatchingOrderDisposition.RESTING -> {
                    require(after.status == OrderReservationStatus.ACTIVE)
                }

                MatchingOrderDisposition.TERMINAL -> {
                    require(after.status == OrderReservationStatus.SETTLED)
                }

                MatchingOrderDisposition.NOT_EXECUTED -> {
                    require(after.status == OrderReservationStatus.RELEASED)
                }

                MatchingOrderDisposition.CANCELLED, MatchingOrderDisposition.EXPIRED -> {
                    error("resting order release effect in a submit result")
                }

                MatchingOrderDisposition.MARKET_TERMINATED,
                MatchingOrderDisposition.IOC_TERMINATED,
                MatchingOrderDisposition.FOK_TERMINATED,
                -> {
                    require(
                        after.status == OrderReservationStatus.SETTLED || after.status == OrderReservationStatus.RELEASED,
                    )
                }
            }
        }
    }

    private fun settlementFact(
        result: MatchingResultEnvelope,
        settlement: OrderSettlementCandidate,
    ): SettlementFact {
        val fills =
            settlement.settlements.mapIndexed { index, fill ->
                val trade = result.events[index] as TradeExecuted
                SettledTrade(trade, fill.transaction, fill.makerPlan.actualFeeAmount, fill.takerPlan.actualFeeAmount)
            }
        return SettlementFact(result.stream, result.resultSequence, fills)
    }
}
