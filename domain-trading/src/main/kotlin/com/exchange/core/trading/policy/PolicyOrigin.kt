package com.exchange.core.trading.policy

import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.trading.encoding.TradingDigest
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.util.HexFormat

object PolicyOrigin {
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
            TradingDigest.sha256 { output ->
                output.writeText("order-terms-v1")
                output.writeLong(lineage.high)
                output.writeLong(lineage.low)
                output.writeLong(admissionSequence)
                output.writeLong(marketAdmissionSequence)
                output.writeText(order.userId.value, strict = true)
                output.writeText(order.orderId.value, strict = true)
                output.writeText(order.marketId.value, strict = true)
                output.writeText(order.orderType.name)
                output.writeText(order.side.name)
                output.writeText(order.timeInForce.name)
                output.writeLong(order.price?.value ?: 0L)
                output.writeLong(order.quantity?.value ?: -1L)
                output.writeLong(order.quoteBudget?.value ?: -1L)
                output.writeByte(if (order.expiresAtEpochMillis == null) 0 else 1)
                order.expiresAtEpochMillis?.let(output::writeLong)
                PolicyContextBody.forOrder(context).writeTo(output)
            }
        return HexFormat.of().formatHex(proof)
    }

    fun requireBound(
        context: TradingMarketContext,
        order: OrderAdmissionInput,
        lineage: ClusterLineage,
        admissionSequence: Long,
        marketAdmissionSequence: Long,
    ) {
        if (context.stamp == null) {
            require(!context.market.rules.isPublished && context.market.entryStep == context.market.quantityStep)
            return
        }
        require(context.stamp.termsHash == termsHash(context, order, lineage, admissionSequence, marketAdmissionSequence)) {
            "original order policy differs"
        }
    }
}
