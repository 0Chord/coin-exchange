package com.exchange.core.trading.protocol.dispatch

import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.tradingTextBytes

/**
 * 논리 charge v1. 문자열은 4-byte 길이와 UTF-8 본문, enum은 4-byte slot이다.
 * order는 3문자열+3enum+2long, reservation은 4문자열+2enum+9long+1flag,
 * context는 3문자열+2int+2long+2enum+3long이다. 활성 slot은 version/int,
 * 두 sequence/long와 phase/enum을 더한다. 전달 slot은 version/int, 두 lineage,
 * route market, epoch/version/3sequence/long, direction/enum, reserve ID를 더한다.
 * 실제 wire/JVM 객체 크기가 아니며, 공유하는 원본/정책도 각 예산에서 보수적으로 센다.
 */
internal class DispatchAdmission(
    val order: OrderAdmissionInput,
    val context: TradingMarketContext,
) {
    val activeBytes: Long
    val dispatchBytes: Long

    init {
        val market = context.market
        val orderMarketBytes = text(order.marketId.value)
        val orderKeyBytes = orderMarketBytes + text(order.orderId.value)
        val orderIdentifiers = orderKeyBytes + text(order.userId.value)
        val baseBytes = text(market.baseAssetId.value)
        val quoteBytes = text(market.quoteAssetId.value)
        val reserveAssetBytes = if (order.side == Side.BUY) quoteBytes else baseBytes
        val contextMarketBytes = if (market.marketId == order.marketId) orderMarketBytes else text(market.marketId.value)
        val orderBytes =
            28L + orderIdentifiers + (if (order.orderType == OrderType.MARKET) 64L else 0L) +
                (if (order.expiresAtEpochMillis == null) 0L else Long.SIZE_BYTES.toLong())
        val reservationBytes = 81L + orderIdentifiers + reserveAssetBytes
        val contextBytes =
            56L + contextMarketBytes + baseBytes + quoteBytes +
                (if (market.marketOrderProtectionBps == null) 0L else 8L) +
                (if (market.rules.isConfigured) Int.SIZE_BYTES + PolicyCodec.initialRuleSize(market.rules) else 0) +
                (if (context.stamp == null) 0L else PolicyCodec.contextSize(context) + text(context.stamp.tierId))
        activeBytes = 24L + orderBytes + reservationBytes + contextBytes
        dispatchBytes = activeBytes + (80L - 24L) + orderKeyBytes
    }

    private fun text(value: String): Long = Int.SIZE_BYTES.toLong() + tradingTextBytes(value)
}
