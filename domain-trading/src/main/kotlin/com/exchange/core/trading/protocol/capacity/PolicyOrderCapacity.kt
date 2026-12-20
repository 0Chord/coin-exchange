package com.exchange.core.trading.protocol.capacity

import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.protocol.dispatch.FundsDispatchCharge

/** 발행 뒤 시장가를 열거나 등급을 추가해도 V2 접수와 잔량 취소가 전달될 수 있어야 한다. */
internal class PolicyOrderCapacity(
    maxIdentifierBytes: Int,
) {
    private val text = Int.SIZE_BYTES.toLong() + maxIdentifierBytes
    private val limit = FundsDispatchCharge.MIN_DISPATCH_BYTES + 12 * text + POLICY_BYTES
    val admission = limit + MARKET_ORDER_BYTES
    val cancellation = limit + Long.SIZE_BYTES + 96L + maxIdentifierBytes
    val active = admission - 2 * text - (80L - 24L)

    companion object {
        private const val TIER_ID_BYTES = Int.SIZE_BYTES + 64L
        private const val PROTECTION_BYTES = 8L
        private const val MARKET_ORDER_BYTES = 64L
        const val POLICY_BYTES = PolicyCodec.MAX_CONTEXT_BYTES + TIER_ID_BYTES + PROTECTION_BYTES
        const val POLICY_MARKET_BYTES = POLICY_BYTES + MARKET_ORDER_BYTES
    }
}
