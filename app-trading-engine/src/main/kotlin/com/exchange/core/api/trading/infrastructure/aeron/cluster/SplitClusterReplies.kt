package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryReply
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.Publication
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import org.agrona.concurrent.UnsafeBuffer

internal class SplitClusterReplies(
    private val node: SplitTradingSession,
    val resultCodec: SplitResultDeliveryCodec,
) {
    val codec = SplitOrderDeliveryCodec(node.configuration.inputContractVersion)

    init {
        require(resultCodec.inputContractVersion == node.configuration.inputContractVersion) { "result input contract differs" }
    }

    val queryCodec = OrderQuerySourceCodec(node.configuration.inputContractVersion)

    fun resultResponse(
        correlationId: Long,
        code: String,
    ) = SplitResultDeliveryReply(
        correlationId,
        code,
        node.role,
        if (node.role == TradingServiceRole.FUNDS) node.configuration.fundsLineage else node.configuration.matchingLineage,
        node.configuration.resultTopologySha256,
        node.appliedLogPosition,
        lifecycle = node.lifecycle,
    )

    fun response(
        correlationId: Long,
        code: String,
    ) = SplitOrderDeliveryReply(
        correlationId,
        code,
        node.role,
        if (node.role == TradingServiceRole.FUNDS) node.configuration.fundsLineage else node.configuration.matchingLineage,
        node.configuration.topologySha256,
        node.appliedLogPosition,
        lifecycle = node.lifecycle.name,
    )

    /** 재생과 팔로워의 모의 응답은 실제 송신으로 집계하지 않는다. */
    fun send(
        session: ClientSession?,
        reply: SplitOrderDeliveryReply,
    ) {
        if (session == null || !canSend()) return
        offerReply(session, codec.encodeReply(reply))
    }

    fun offerReply(
        session: ClientSession,
        bytes: ByteArray,
    ): Boolean {
        val buffer = UnsafeBuffer(bytes)
        repeat(3) {
            if (!canSend()) return false
            val offered = session.offer(buffer, 0, bytes.size)
            if (offered > 0) return true
            if (offered == Publication.CLOSED || offered == Publication.MAX_POSITION_EXCEEDED || offered == Publication.NOT_CONNECTED) {
                return false
            }
            node.cluster.idleStrategy().idle()
        }
        return false
    }

    fun sendResult(
        session: ClientSession?,
        reply: SplitResultDeliveryReply,
    ) {
        if (session == null || !canSend()) return
        offerReply(session, resultCodec.encodeReply(reply))
    }

    fun canSend(): Boolean = node.liveLeader && node.cluster.role() == Cluster.Role.LEADER
}
