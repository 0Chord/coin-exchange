package com.exchange.core.trading.policy

import com.exchange.core.trading.request.topology.TradingMarketContext
import java.util.Arrays
import java.util.HexFormat

internal class PolicyContextTemplate(
    bytes: ByteArray,
) {
    private val encoded = bytes.copyOf()
    val context = PolicyCodec.decodeContext(encoded)

    /** CTX1의 마지막 32바이트만 주문별 지문이다. 호출자는 새 지문을 주문 원본과 다시 대조한다. */
    fun decodeIfSamePolicy(bytes: ByteArray): TradingMarketContext? {
        if (bytes.size != encoded.size) return null
        val end = bytes.size - TERMS_HASH_BYTES
        if (!Arrays.equals(bytes, 0, end, encoded, 0, end)) return null
        val termsHash = HexFormat.of().formatHex(bytes, end, bytes.size)
        return context.copy(stamp = requireNotNull(context.stamp).copy(termsHash = termsHash))
    }

    private companion object {
        const val TERMS_HASH_BYTES = 32
    }
}
