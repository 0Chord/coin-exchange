package com.exchange.core.trading.policy

import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketContext

object PolicyOrigin {
    private val emptyHash = "0".repeat(64)

    fun bind(
        context: TradingMarketContext,
        order: OrderAdmissionInput,
        lineage: ClusterLineage,
        admissionSequence: Long,
        marketAdmissionSequence: Long,
    ): TradingMarketContext {
        val stamp = requireNotNull(context.stamp)
        val hash = termsHash(context, order, lineage, admissionSequence, marketAdmissionSequence)
        return context.copy(stamp = stamp.copy(termsHash = hash))
    }

    private fun termsHash(
        context: TradingMarketContext,
        order: OrderAdmissionInput,
        lineage: ClusterLineage,
        admissionSequence: Long,
        marketAdmissionSequence: Long,
    ): String {
        require(context.market.marketId == order.marketId && context.stamp?.tierId == context.feePolicySnapshot.feeTier.name)
        val proof =
            PolicyWriter().apply {
                text("order-terms-v1")
                long(lineage.high)
                long(lineage.low)
                long(admissionSequence)
                long(marketAdmissionSequence)
                text(order.userId.value)
                text(order.orderId.value)
                text(order.marketId.value)
                text(order.orderType.name)
                text(order.side.name)
                text(order.timeInForce.name)
                long(order.price?.value ?: 0L)
                long(order.quantity?.value ?: -1L)
                long(order.quoteBudget?.value ?: -1L)
                bool(order.expiresAtEpochMillis != null)
                order.expiresAtEpochMillis?.let(::long)
                context(context, termsHash = emptyHash)
            }
        return PolicyCodec.hash(proof.bytes())
    }

    fun requireBound(
        context: TradingMarketContext,
        order: OrderAdmissionInput,
        lineage: ClusterLineage,
        admissionSequence: Long,
        marketAdmissionSequence: Long,
    ) {
        if (context.stamp == null) {
            require(context.market.rules == null && context.market.entryStep == context.market.quantityStep)
            return
        }
        require(context.stamp.termsHash == termsHash(context, order, lineage, admissionSequence, marketAdmissionSequence)) {
            "original order policy differs"
        }
    }
}
