package com.exchange.core.trading.funding

import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.TradingOrderKey
import com.exchange.core.settlement.OrderSettlementCalculator
import com.exchange.core.trading.funding.state.BoundedMarketProgress
import com.exchange.core.trading.funding.state.BoundedTradingData
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.funding.state.FundsResultData
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.time.Instant

internal class FundsResultApplication(
    private val session: FundingSession,
) {
    private val settlement = FundsSettlementPreparation(session)
    private val release = FundsOrderRelease(session)

    fun apply(
        result: MatchingResultEnvelope,
        appliedAt: Instant,
        settlementCalculator: OrderSettlementCalculator,
        atLogPosition: Long,
    ): FundsResultReply {
        val reply = applyFinancialResult(result, appliedAt, settlementCalculator, atLogPosition)
        return when (reply.status) {
            FundsResultStatus.APPLIED, FundsResultStatus.DUPLICATE, FundsResultStatus.PRUNED -> {
                reply.copy(ack = checkNotNull(session.results).ack(result.stream.marketId))
            }

            else -> {
                reply
            }
        }
    }

    fun applyBatch(
        batch: List<MatchingResultEnvelope>,
        appliedAt: Instant,
        settlementCalculator: OrderSettlementCalculator,
        atLogPosition: Long,
    ): FundsResultReply {
        require(batch.size >= 2)
        val first = batch.first()
        for (index in 1 until batch.size) {
            val result = batch[index]
            require(
                result.stream == first.stream &&
                    checkNotNull(session.dispatchConfiguration).context(first.stream.marketId).accepts(result.input.context) &&
                    result.resultSequence > 0 && result.resultSequence - 1 == batch[index - 1].resultSequence,
            )
        }
        val state = checkNotNull(session.results)
        var status = FundsResultStatus.APPLIED
        for ((index, result) in batch.withIndex()) {
            val applied = applyFinancialResult(result, appliedAt, settlementCalculator, atLogPosition)
            status = applied.status
            when (status) {
                FundsResultStatus.APPLIED, FundsResultStatus.DUPLICATE, FundsResultStatus.PRUNED -> {
                    Unit
                }

                FundsResultStatus.RETRYABLE_CAPACITY -> {
                    val ack = if (index == 0) null else state.ack(first.stream.marketId)
                    return applied.copy(ack = ack, expectedSequence = result.resultSequence)
                }

                else -> {
                    return applied
                }
            }
        }
        return FundsResultReply(status, state.ack(first.stream.marketId))
    }

    /** 전체 후보를 검사한 뒤 금융·결과 prefix·전달 확인을 한 소유자의 변경으로 반영한다. */
    private fun applyFinancialResult(
        result: MatchingResultEnvelope,
        appliedAt: Instant,
        settlementCalculator: OrderSettlementCalculator,
        atLogPosition: Long,
    ): FundsResultReply {
        val current = session.runningBounded()
        val configuration = checkNotNull(session.dispatchConfiguration) { "result settlement requires a funds role" }
        val currentResults = checkNotNull(session.results)
        if (!currentResults.matches(result.stream)) return FundsResultReply(FundsResultStatus.INVALID_STREAM)
        val configured = configuration.context(result.stream.marketId)
        rejectInvalidOrRepeated(result, configuration, currentResults, configured)?.let { return it }
        val context = result.input.context
        if (result.input.isCancellation || result.outcome == MatchingOutcome.EXPIRED) {
            return release.apply(result, appliedAt, atLogPosition, context)
        }
        val progress = current.markets.getValue(result.stream.marketId)
        val candidate =
            try {
                settlement.prepare(result, current, progress, context, appliedAt, settlementCalculator, atLogPosition)
                    ?: return FundsResultReply(FundsResultStatus.RETRYABLE_CAPACITY)
            } catch (_: IllegalArgumentException) {
                return FundsResultReply(FundsResultStatus.INVALID_RESULT)
            } catch (_: IllegalStateException) {
                return FundsResultReply(FundsResultStatus.INVALID_RESULT)
            } catch (_: ArithmeticException) {
                return FundsResultReply(FundsResultStatus.INVALID_RESULT)
            }
        session.boundedMutation { commitSettlement(candidate, result, current, currentResults, context, progress) }
        session.archiveFacts?.let { recordSettlement(it, result, candidate, atLogPosition) }
        return appliedFundsResult
    }

    private fun rejectInvalidOrRepeated(
        result: MatchingResultEnvelope,
        configuration: FundsDispatchConfiguration,
        currentResults: FundsResultData,
        context: TradingMarketContext,
    ): FundsResultReply? {
        val inputStream = configuration.stream(result.stream.marketId)
        if (result.resultSequence <= 0 || result.input.dispatchSequence !in 1..result.resultSequence ||
            result.formatVersion != configuration.inputContractVersion ||
            (configuration.inputContractVersion == 1 && result.input.marketAdmissionSequence != result.resultSequence) ||
            result.input.marketAdmissionSequence !in 1..result.resultSequence || result.input.admissionSequence <= 0 ||
            result.effects.size.toLong() > session.resultLimits.maxResultEvents.toLong() + 1 ||
            result.eventCount > session.resultLimits.maxResultEvents
        ) {
            return FundsResultReply(FundsResultStatus.INVALID_RESULT)
        }
        if (result.input.stream != inputStream || !context.accepts(result.input.context) ||
            result.effects.any { it.origin.stream != inputStream || !context.accepts(it.origin.context) }
        ) {
            return FundsResultReply(FundsResultStatus.INVALID_STREAM)
        }

        fun validApprovalIdentity(input: FundsOrderDispatch): Boolean =
            input.formatVersion == configuration.inputContractVersion && input.admissionSequence > 0 && input.dispatchSequence > 0 &&
                (configuration.inputContractVersion != 1 || input.marketAdmissionSequence == input.dispatchSequence) &&
                input.marketAdmissionSequence in 1..input.dispatchSequence &&
                input.order.marketId == result.stream.marketId &&
                TradingIdentifiers.matchesOrder(input.order.orderId, configuration.manifest.lineage, input.admissionSequence)
        if (!validApprovalIdentity(result.input) ||
            result.effects.any { effect -> effect.origin !== result.input && !validApprovalIdentity(effect.origin) }
        ) {
            return FundsResultReply(FundsResultStatus.INVALID_RESULT)
        }
        try {
            if (result.canonicalBytes > session.resultLimits.maxSingleResultBytes) return FundsResultReply(FundsResultStatus.INVALID_RESULT)
        } catch (_: IllegalArgumentException) {
            return FundsResultReply(FundsResultStatus.INVALID_RESULT)
        } catch (_: ArithmeticException) {
            return FundsResultReply(FundsResultStatus.INVALID_RESULT)
        }
        currentResults.repeated(result)?.let { return FundsResultReply(it) }
        val next = Math.addExact(currentResults.through(result.stream.marketId), 1L)
        if (result.resultSequence != next) return FundsResultReply(FundsResultStatus.GAP, expectedSequence = next)
        val settledDispatch = currentResults.dispatchedThrough(result.stream.marketId)
        val dispatchedInput = result.dispatchedInput
        if (dispatchedInput == null) {
            if (result.input.dispatchSequence > settledDispatch) return FundsResultReply(FundsResultStatus.INVALID_RESULT)
        } else if (settledDispatch == Long.MAX_VALUE || dispatchedInput.dispatchSequence != settledDispatch + 1) {
            return FundsResultReply(FundsResultStatus.INVALID_RESULT)
        }
        return null
    }

    private fun commitSettlement(
        candidate: FundsFinancialResultCandidate,
        result: MatchingResultEnvelope,
        current: BoundedTradingData,
        currentResults: FundsResultData,
        context: TradingMarketContext,
        progress: BoundedMarketProgress,
    ) {
        for (change in candidate.settlement.balanceChanges) {
            current.balances[TradingBalanceKey(change.next.userId, change.next.assetId)] = change.next
        }
        val reservationChanges = candidate.settlement.reservationChanges
        if (candidate.directSingleFill) {
            candidate.participants[1].reservation = reservationChanges[0].next
            candidate.taker.reservation = reservationChanges[1].next
        } else {
            for (change in reservationChanges) {
                current.liveByOrder.getValue(TradingOrderKey(change.next)).reservation = change.next
            }
        }
        candidate.nextFeeRevenue?.let { current.feeRevenue[context.market.quoteAssetId] = it }
        if (result.effects.first().disposition == MatchingOrderDisposition.RESTING) candidate.taker.phase = LiveOrderPhase.RESTING
        for (live in candidate.participants) {
            if (live.reservation.status != OrderReservationStatus.ACTIVE) {
                current.removeActive(live, progress)
                checkNotNull(session.dispatch).finish(live.order.marketId, live.activeDispatchBytes)
                session.finishApproval(live.admissionSequence)
                session.cancellations.retainTerminal(live.key, live.reservation, result)
            }
        }
        current.finishPending(progress, candidate.taker)
        currentResults.record(candidate.receipt)
        candidate.settlementFact?.let { session.querySettlements?.record(it) }
        candidate.ledgerBatch?.let { checkNotNull(session.ledger).record(it) }
        checkNotNull(session.dispatch).acknowledgeSettled(result.stream.marketId, result.input.dispatchSequence)
    }

    private fun recordSettlement(
        archive: FundsArchiveFacts,
        result: MatchingResultEnvelope,
        candidate: FundsFinancialResultCandidate,
        atLogPosition: Long,
    ) {
        val fact = candidate.settlementFact
        val provedLedger = candidate.provedLedger
        if (provedLedger != null) {
            archive.singleFillLedger(atLogPosition, provedLedger)
        } else if (fact != null) {
            archive.settlement(fact, atLogPosition, candidate.ledgerTransactions)
        } else {
            check(!archive.capturesOrderQueryFacts)
            archive.ledger(atLogPosition, candidate.ledgerTransactions)
        }
        archive.appliedResult(result)
    }
}
