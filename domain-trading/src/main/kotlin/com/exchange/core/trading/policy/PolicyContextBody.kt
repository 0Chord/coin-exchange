package com.exchange.core.trading.policy

import com.exchange.core.trading.encoding.TradingDigest
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.nio.ByteBuffer
import java.util.HexFormat

/** 주문 지문을 계산할 때는 끝의 32바이트를 0으로 두고, 전송할 때만 해당 주문의 지문을 붙인다. */
internal class PolicyContextBody private constructor(
    private val policy: TradingMarketContext,
) {
    private val bytes = PolicyWriter().apply { context(policy, includeTermsHash = false) }.bytes()

    fun writeTo(digest: TradingDigest) = digest.writeBytes(bytes)

    fun encode(
        header: Int,
        termsHash: String,
    ): ByteArray {
        val size = Int.SIZE_BYTES + bytes.size
        require(size <= PolicyCodec.MAX_CONTEXT_BYTES) { "policy exceeds byte budget" }
        return ByteBuffer
            .allocate(size)
            .putInt(header)
            .put(bytes, 0, bytes.size - HASH_BYTES)
            .put(HexFormat.of().parseHex(termsHash))
            .array()
    }

    companion object {
        private const val HASH_BYTES = 32
        private val recent = ThreadLocal.withInitial { arrayOfNulls<PolicyContextBody>(2) }

        /** 같은 체결의 매수와 매도 정책을 번갈아 쓸 수 있도록 스레드마다 두 본문만 보관한다. */
        fun forOrder(context: TradingMarketContext): PolicyContextBody {
            val bodies = recent.get()
            for (body in bodies) {
                if (body != null && body.policy.hasSamePolicy(context)) return body
            }
            val body = PolicyContextBody(context)
            bodies[1] = bodies[0]
            bodies[0] = body
            return body
        }
    }
}
