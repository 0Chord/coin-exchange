package com.exchange.core.api.trading.infrastructure.history.snapshot

import com.exchange.core.common.UserId
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.trading.history.checkpoint.TradingRecoveryState
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.inbox.TradingInboxEntrySnapshot
import com.exchange.core.trading.request.topology.TradingMarketContext

/** 접수 원문이 남은 위치마다 정책의 주문별 지문을 독립적으로 대조한다. */
internal class SnapshotTerms(
    private val state: TradingRecoveryState,
) {
    private val markets = state.manifest.markets.associateBy { it.market.marketId }

    fun verify() {
        for (live in state.liveOrders) {
            val applied = live.appliedContext
            val context = applied ?: markets.getValue(live.order.marketId)
            require(context.feePolicySnapshot == live.reservation.feePolicySnapshot) { "live order fee terms differ" }
            if (applied != null) verifyOrigin(applied, live.order, live.admissionSequence, live.marketAdmissionSequence)
        }
        for (channel in state.inbox.channels) {
            for (entry in channel.entries) verifyReceipt(channel.userId, entry)
        }
    }

    private fun verifyReceipt(
        user: UserId,
        entry: TradingInboxEntrySnapshot,
    ) {
        val intent = entry.intent
        val receipt = entry.receipt
        val applied = entry.appliedContext
        if (receipt.code != AdmissionCode.ACCEPTED) {
            require(applied == null)
            return
        }
        require(applied?.stamp == receipt.stamp) { "request terms differ from admission receipt" }
        if (applied == null) {
            require(intent.expectedMarketRevision == null)
            return
        }
        val stamp = requireNotNull(receipt.stamp)
        require(stamp.marketRevision == intent.expectedMarketRevision && stamp.memberRevision == intent.expectedMemberRevision)
        val order =
            OrderAdmissionInput(
                intent.marketId,
                requireNotNull(receipt.orderId),
                user,
                intent.side,
                intent.orderType,
                intent.timeInForce,
                intent.price,
                intent.quantity,
                intent.quoteBudget,
                intent.expiresAtEpochMillis,
            )
        verifyOrigin(applied, order, requireNotNull(receipt.admissionSequence), requireNotNull(receipt.marketAdmissionSequence))
    }

    private fun verifyOrigin(
        applied: TradingMarketContext,
        order: OrderAdmissionInput,
        admission: Long,
        marketAdmission: Long,
    ) {
        require(applied.stamp != null && markets.getValue(order.marketId).accepts(applied))
        PolicyOrigin.requireBound(applied, order, state.manifest.lineage, admission, marketAdmission)
    }
}
