package com.exchange.core.api.trading.infrastructure.aeron.transport

import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import io.aeron.cluster.client.AeronCluster
import org.agrona.concurrent.UnsafeBuffer
import java.util.concurrent.atomic.AtomicReference

object AeronSplitOrderDeliveryConnectionFactory : SplitOrderDeliveryConnectionFactory {
    override fun begin(
        endpoint: SplitOrderDeliveryEndpoint,
        timeoutNs: Long,
        onReply: (SplitOrderDeliveryReply) -> Unit,
    ): SplitOrderDeliveryConnectAttempt {
        val failure = AtomicReference<Throwable?>()
        val codec = SplitOrderDeliveryCodec(endpoint.inputContractVersion)
        val context =
            AeronCluster
                .Context()
                .aeronDirectoryName(endpoint.driverDirectory)
                .ingressChannel(TradingAeronRuntime.UDP_CHANNEL)
                .ingressEndpoints(endpoint.ingressEndpoints)
                .egressChannel("aeron:udp?endpoint=${endpoint.egressEndpoint}")
                .messageTimeoutNs(timeoutNs)
                .errorHandler { failure.compareAndSet(null, it) }
                .egressListener { _, _, buffer, offset, length, _ ->
                    require(length in SplitOrderDeliveryCodec.HEADER_BYTES..SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES) {
                        "invalid split reply length"
                    }
                    val bytes = ByteArray(length)
                    buffer.getBytes(offset, bytes)
                    codec.decodeReplies(bytes).forEach(onReply)
                }
        val attempt =
            try {
                AeronCluster.asyncConnect(context)
            } catch (error: Throwable) {
                context.close()
                throw error
            }
        return object : SplitOrderDeliveryConnectAttempt {
            override val aeronContext: AeronCluster.Context get() = context

            override fun poll(): SplitOrderDeliveryConnection? {
                failure.get()?.let { throw IllegalStateException("split connection failed", it) }
                val cluster = attempt.poll() ?: return null
                try {
                    require(
                        cluster.ingressPublication().maxMessageLength() >=
                            SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES + AeronCluster.SESSION_HEADER_LENGTH,
                    ) {
                        "split ingress maximum message length is too small"
                    }
                } catch (error: Throwable) {
                    cluster.close()
                    throw error
                }
                return object : SplitOrderDeliveryConnection {
                    override val isClosed: Boolean get() = cluster.isClosed
                    override val aeronCluster: AeronCluster get() = cluster

                    override fun offer(bytes: ByteArray): Long {
                        require(bytes.size <= SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES)
                        return cluster.offer(UnsafeBuffer(bytes), 0, bytes.size)
                    }

                    override fun poll(): Int {
                        failure.get()?.let { throw IllegalStateException("split transport failed", it) }
                        return cluster.pollEgress()
                    }

                    override fun keepAlive(): Boolean = cluster.sendKeepAlive()

                    override fun close() = cluster.close()
                }
            }

            override fun close() = attempt.close()
        }
    }
}
