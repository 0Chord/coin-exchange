package com.exchange.core.api.trading.infrastructure.aeron.transport

import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryReply
import io.aeron.cluster.client.AeronCluster
import org.agrona.concurrent.UnsafeBuffer
import java.util.concurrent.atomic.AtomicReference

object AeronSplitResultDeliveryConnectionFactory : SplitResultDeliveryConnectionFactory {
    override fun begin(
        endpoint: SplitOrderDeliveryEndpoint,
        timeoutNs: Long,
        onReply: (SplitResultDeliveryReply) -> Unit,
    ): SplitResultDeliveryConnectAttempt {
        val failure = AtomicReference<Throwable?>()
        val codec = SplitResultDeliveryCodec(endpoint.inputContractVersion)
        val context =
            AeronCluster
                .Context()
                .aeronDirectoryName(endpoint.driverDirectory)
                .ingressChannel("aeron:udp?term-length=${TradingAeronRuntime.TERM_LENGTH_BYTES}")
                .ingressEndpoints(endpoint.ingressEndpoints)
                .egressChannel("aeron:udp?endpoint=${endpoint.egressEndpoint}")
                .messageTimeoutNs(timeoutNs)
                .errorHandler { failure.compareAndSet(null, it) }
                .egressListener { _, _, buffer, offset, length, _ ->
                    require(length in SplitResultDeliveryCodec.HEADER_BYTES..SplitResultDeliveryCodec.MAX_MESSAGE_BYTES) {
                        "invalid result reply length"
                    }
                    val bytes = ByteArray(length)
                    buffer.getBytes(offset, bytes)
                    onReply(codec.decodeReply(bytes))
                }
        val attempt =
            try {
                AeronCluster.asyncConnect(context)
            } catch (error: Throwable) {
                context.close()
                throw error
            }
        return object : SplitResultDeliveryConnectAttempt {
            override fun poll(): SplitResultDeliveryConnection? {
                failure.get()?.let { throw IllegalStateException("split connection failed", it) }
                val cluster = attempt.poll() ?: return null
                try {
                    require(
                        cluster.ingressPublication().maxMessageLength() >=
                            SplitResultDeliveryCodec.MAX_MESSAGE_BYTES + AeronCluster.SESSION_HEADER_LENGTH,
                    ) {
                        "result ingress maximum message length is too small"
                    }
                } catch (error: Throwable) {
                    cluster.close()
                    throw error
                }
                return object : SplitResultDeliveryConnection {
                    override val isClosed: Boolean get() = cluster.isClosed

                    override fun offer(bytes: ByteArray): Long {
                        require(bytes.size <= SplitResultDeliveryCodec.MAX_MESSAGE_BYTES)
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
