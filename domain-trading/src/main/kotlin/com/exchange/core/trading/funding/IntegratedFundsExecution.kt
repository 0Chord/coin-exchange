package com.exchange.core.trading.funding

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingOrderKey
import com.exchange.core.trading.request.execution.ExecuteAdmission
import com.exchange.core.trading.settlement.OrderSettlementCandidate
import com.exchange.core.trading.settlement.orderKeyOf
import java.math.BigInteger

internal class IntegratedFundsExecution(
    private val session: FundingSession,
) {
    fun executionInput(command: ExecuteAdmission): BoundedFundingExecution? {
        check(session.dispatch == null) { "split funds execution requires the matching result protocol" }
        val current = session.runningBounded()
        require(command.lineage == current.manifest.lineage) { "execution lineage differs" }
        val context = requireNotNull(current.contexts[command.marketId]) { "execution market is not registered" }
        val progress = current.markets.getValue(command.marketId)
        require(command.marketAdmissionSequence > 0 && command.admissionSequence > 0)
        if (command.marketAdmissionSequence <= progress.executedThrough) return null
        require(command.marketAdmissionSequence == Math.addExact(progress.executedThrough, 1L)) { "execution is out of order" }
        val live = requireNotNull(progress.pending.firstOrNull()) { "execution has no pending order" }
        require(live.admissionSequence == command.admissionSequence && live.marketAdmissionSequence == command.marketAdmissionSequence) {
            "execution target differs from first pending order"
        }
        return BoundedFundingExecution(current.manifest, context, live.snapshot())
    }

    fun liveOrder(
        marketId: MarketId,
        orderId: OrderId,
    ): TradingLiveOrderSnapshot? = session.runningBounded().liveByOrder[TradingOrderKey(marketId, orderId)]?.snapshot()

    fun applyExecution(
        input: BoundedFundingExecution,
        settlement: OrderSettlementCandidate,
        resting: Boolean,
        nextFeeRevenue: BigInteger?,
    ): List<OrderAdmissionInput> {
        check(session.dispatch == null) { "split funds execution requires the matching result protocol" }
        val current = session.runningBounded()
        check(input.manifest == current.manifest)
        val progress = current.markets.getValue(input.live.order.marketId)
        val live = checkNotNull(progress.pending.firstOrNull())
        check(live.snapshot() == input.live) { "financial execution input has changed" }
        check(settlement.order == live.order) { "financial settlement order differs" }
        current.settlementChecks.validateSettlementCurrent(settlement)
        return session.boundedMutation {
            for (change in settlement.balanceChanges) {
                current.balances[TradingBalanceKey(change.next.userId, change.next.assetId)] = change.next
            }
            for (change in settlement.reservationChanges) {
                current.liveByOrder.getValue(orderKeyOf(change.next)).reservation = change.next
            }
            nextFeeRevenue?.let { current.feeRevenue[input.context.market.quoteAssetId] = it }
            if (resting) live.phase = LiveOrderPhase.RESTING
            val terminal =
                settlement.reservationChanges.mapNotNull { change ->
                    current.liveByOrder
                        .getValue(orderKeyOf(change.next))
                        .takeIf { it.reservation.status != OrderReservationStatus.ACTIVE }
                }
            for (finished in terminal) {
                current.removeActive(finished, progress)
            }
            current.finishPending(progress, live)
            terminal.map { it.order }
        }
    }
}
