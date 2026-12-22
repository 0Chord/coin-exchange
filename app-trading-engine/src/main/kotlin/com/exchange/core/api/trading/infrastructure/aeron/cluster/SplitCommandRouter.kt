package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import io.aeron.cluster.service.ClientSession
import org.agrona.DirectBuffer
import java.nio.ByteOrder

internal class SplitCommandRouter(
    private val node: SplitTradingSession,
    replies: SplitClusterReplies,
    delivery: SplitDeliveryReads,
) {
    private val orders = SplitOrderHandler(node, replies, delivery)
    private val results = SplitResultHandler(node, replies, delivery)
    val queries = SplitQueryHandler(node, replies)

    fun handle(
        session: ClientSession?,
        timestamp: Long,
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
    ) {
        if (offset >= 0 && length in 4..OrderQuerySourceCodec.MAX_CONTROL_BYTES && offset <= buffer.capacity() - length &&
            OrderQuerySourceCodec.isQueryFrame(buffer, offset, length)
        ) {
            queries.handle(session, ByteArray(length).also { buffer.getBytes(offset, it) })
            node.refreshReadiness()
            return
        }
        val bytes =
            try {
                readDelivery(buffer, offset, length)
            } catch (_: IllegalArgumentException) {
                node.malformedMessages++
                return
            }
        if (isOrderFrame(buffer, offset)) {
            orders.handle(session, timestamp, bytes)
        } else {
            results.handle(session, timestamp, bytes)
            node.refreshReadiness()
        }
    }

    private fun readDelivery(
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
    ): ByteArray {
        require(offset >= 0 && length in 8..SplitResultDeliveryCodec.MAX_MESSAGE_BYTES && offset <= buffer.capacity() - length) {
            "invalid split frame range"
        }
        val orderFrame = isOrderFrame(buffer, offset)
        val resultFrame = (buffer.getShort(offset, ByteOrder.LITTLE_ENDIAN).toInt() and 65535) == 89
        require(orderFrame || resultFrame) { "unknown split schema" }
        require(if (orderFrame) length <= SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES else length >= SplitResultDeliveryCodec.HEADER_BYTES)
        return ByteArray(length).also { buffer.getBytes(offset, it) }
    }

    /** 스키마 88의 길이 필드가 89와 같아도 주문 헤더가 우선한다. */
    private fun isOrderFrame(
        buffer: DirectBuffer,
        offset: Int,
    ) = (buffer.getShort(offset + 4, ByteOrder.LITTLE_ENDIAN).toInt() and 65535) == 88
}
