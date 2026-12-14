package com.exchange.core.trading.protocol.dispatch

import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.trading.admission.OrderAdmissionInput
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
object FundsDispatchCharge {
    internal const val MIN_DISPATCH_BYTES = 28L + 81L + 56L + 80L

    fun active(
        order: OrderAdmissionInput,
        context: TradingMarketContext,
    ): Long = charge(order, context, dispatch = false)

    fun dispatch(
        order: OrderAdmissionInput,
        context: TradingMarketContext,
    ): Long = charge(order, context, dispatch = true)

    internal fun dispatchFromActive(
        order: OrderAdmissionInput,
        activeBytes: Long,
    ): Long = activeBytes + (80L - 24L) + text(order.marketId.value) + text(order.orderId.value)

    private fun charge(
        order: OrderAdmissionInput,
        context: TradingMarketContext,
        dispatch: Boolean,
    ): Long {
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
                if (market.marketOrderProtectionBps == null) 0L else 8L
        val entryBytes = if (dispatch) 80L + orderKeyBytes else 24L
        return entryBytes + orderBytes + reservationBytes + contextBytes
    }

    private fun text(value: String): Long = Int.SIZE_BYTES.toLong() + tradingTextBytes(value)
}
