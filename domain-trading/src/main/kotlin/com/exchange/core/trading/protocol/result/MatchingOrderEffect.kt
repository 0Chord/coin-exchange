package com.exchange.core.trading.protocol.result

import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.Side
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch

data class MatchingOrderEffect(
    val origin: FundsOrderDispatch,
    val beforeQuantity: Quantity?,
    val afterQuantity: Quantity?,
    val disposition: MatchingOrderDisposition,
) {
    val orderId: OrderId get() = origin.order.orderId
    val userId: UserId get() = origin.order.userId
    val side: Side get() = origin.order.side
    internal val canonicalBytes: Long get() = Math.addExact(EFFECT_FIXED_BYTES, origin.dispatchCanonicalBytes)

    private companion object {
        const val EFFECT_FIXED_BYTES = 20L
    }
}
