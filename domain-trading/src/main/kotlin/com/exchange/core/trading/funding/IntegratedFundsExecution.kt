package com.exchange.core.trading.funding

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.execution.ExecuteAdmission
import com.exchange.core.trading.settlement.OrderSettlementCandidate
import java.math.BigInteger

/** 통합 조율자가 읽는 값은 현재 가변 객체의 참조를 포함하지 않는다. */
internal fun FundingSession.executionInput(command: ExecuteAdmission): BoundedFundingExecution? {
    check(dispatch == null) { "split funds execution requires the matching result protocol" }
    val current = runningBounded()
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

internal fun FundingSession.liveOrder(
    marketId: MarketId,
    orderId: OrderId,
): TradingLiveOrderSnapshot? = runningBounded().liveByOrder[marketId to orderId]?.snapshot()

/** 검사를 마친 한 주문의 금융 효과와 진행만 함께 반영한다. 주문장은 통합 조율자가 소유한다. */
internal fun FundingSession.applyExecution(
    input: BoundedFundingExecution,
    settlement: OrderSettlementCandidate,
    resting: Boolean,
    nextFeeRevenue: BigInteger?,
): List<OrderAdmissionInput> {
    check(dispatch == null) { "split funds execution requires the matching result protocol" }
    val current = runningBounded()
    check(input.manifest == current.manifest)
    val progress = current.markets.getValue(input.live.order.marketId)
    val live = checkNotNull(progress.pending.firstOrNull())
    check(live.snapshot() == input.live) { "financial execution input has changed" }
    check(settlement.order == live.order) { "financial settlement order differs" }
    validateSettlementCurrent(settlement)
    return boundedMutation {
        for (change in settlement.balanceChanges) {
            current.balances[TradingBalanceKey(change.next.userId, change.next.assetId)] = change.next
        }
        for (change in settlement.reservationChanges) {
            current.liveByOrder.getValue(change.next.marketId to change.next.orderId).reservation = change.next
        }
        nextFeeRevenue?.let { current.feeRevenue[input.context.market.quoteAssetId] = it }
        if (resting) live.phase = LiveOrderPhase.RESTING
        val terminal =
            settlement.reservationChanges.mapNotNull { change ->
                current.liveByOrder
                    .getValue(change.next.marketId to change.next.orderId)
                    .takeIf { it.reservation.status != OrderReservationStatus.ACTIVE }
            }
        for (finished in terminal) {
            current.liveByOrder.remove(finished.order.marketId to finished.order.orderId)
            current.liveBySequence.remove(finished.admissionSequence)
            progress.activeCount--
        }
        check(progress.pending.removeFirst() === live)
        current.pendingCount--
        progress.executedThrough = live.marketAdmissionSequence
        terminal.map { it.order }
    }
}
