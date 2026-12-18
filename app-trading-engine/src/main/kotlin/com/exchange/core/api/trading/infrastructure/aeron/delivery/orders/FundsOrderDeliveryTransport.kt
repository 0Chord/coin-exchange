package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.api.trading.infrastructure.aeron.configuration.FundsOrderDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.Publication

internal class FundsOrderDeliveryTransport(
    private val configuration: SplitTradingConfiguration,
    fundsEndpoint: SplitOrderDeliveryEndpoint,
    matchingEndpoint: SplitOrderDeliveryEndpoint,
    private val limits: FundsOrderDeliveryLimits,
    private val connectionFactory: SplitOrderDeliveryConnectionFactory,
    private val isCurrentGeneration: () -> Boolean,
    private val onFundsReply: (SplitOrderDeliveryReply) -> Unit,
    private val onMatchingReply: (SplitOrderDeliveryReply) -> Unit,
    private val reconnect: (Long, String) -> Unit,
    private val nanoTime: () -> Long,
    private val preparedConfiguration: () -> SplitTradingConfiguration?,
) : AutoCloseable {
    private val codec = SplitOrderDeliveryCodec(configuration.inputContractVersion)
    private val funds = OrderDeliveryPeer(fundsEndpoint, TradingServiceRole.FUNDS, configuration.fundsLineage)
    private val matching = OrderDeliveryPeer(matchingEndpoint, TradingServiceRole.MATCHING, configuration.matchingLineage)
    private val peers = listOf(funds, matching)
    private var nextCorrelation = 1L
    private var matchingAdvanced = false
    val matchingEpoch: Long get() = matching.epoch
    val ready: Boolean get() = funds.verified && matching.verified

    fun retryAfter(deadline: Long?) {
        funds.retryAt = deadline
        matching.retryAt = deadline
    }

    fun offerMatching(
        frame: OrderDeliveryFrame,
        now: Long,
    ): Int = offer(matching, frame, now)

    fun offerFunds(
        frame: OrderDeliveryFrame,
        now: Long,
    ): Int = offer(funds, frame, now)

    fun prepareDispatch(
        stream: OrderDispatchStream,
        maxEntries: Int,
        byteBudget: Long,
        now: Long,
    ): PreparedOrderDispatch? {
        val correlation = nextCorrelationId()
        val (bytes, count) =
            codec.encodeApplyPrefix(
                correlation,
                stream.batch,
                stream.batchIndex,
                maxEntries,
                byteBudget.toInt(),
                compressBatch = configuration.dispatchBatchCompressionEnabled,
                compactMarketBatch = configuration.compactMarketBatchesEnabled,
                compactLimitBatch = configuration.compactLimitDispatchEnabled,
            ) ?: return null
        return PreparedOrderDispatch(stream, count, OrderDeliveryFrame(correlation, bytes, now))
    }

    fun poll(now: Long): Int {
        var work = 0
        for (peer in peers) {
            if (!isCurrentGeneration()) break
            try {
                if (peer.connection == null && peer.attempt == null && peer.retryAt?.let { now - it >= 0 } != false) {
                    val epoch = ++peer.epoch
                    peer.openedAt = now
                    peer.attempt =
                        connectionFactory.begin(peer.endpoint, limits.attemptTimeoutNs) { reply ->
                            if (peer.epoch == epoch && isCurrentGeneration()) receive(peer, reply)
                        }
                    work++
                }
                val attempt = peer.attempt
                if (attempt != null) {
                    val connection = attempt.poll()
                    if (connection != null) {
                        peer.connection = connection
                        peer.attempt = null
                        attempt.close()
                        peer.lastKeepAlive = now
                        peer.description = frame(SplitOrderDeliveryCommand.DescribePeer, now)
                        work++
                    } else if (now - peer.openedAt >= limits.attemptTimeoutNs) {
                        reconnect(now, "split peer connection attempt timed out")
                        return work + 1
                    }
                }
                val connection = peer.connection ?: continue
                if (connection.isClosed) {
                    reconnect(now, "split peer connection closed")
                    return work + 1
                }
                work += connection.poll()
                if (!isCurrentGeneration() || peer.connection !== connection || connection.isClosed) return work
                if (now - peer.lastKeepAlive >= limits.keepAliveNs) {
                    connection.keepAlive()
                    peer.lastKeepAlive = now
                    work++
                }
                val description = peer.description
                if (!peer.verified && description != null) {
                    if (now - description.createdAt >= limits.attemptTimeoutNs) {
                        reconnect(now, "split peer description timed out")
                        return work + 1
                    }
                    if (!description.accepted) work += offer(peer, description, now)
                }
            } catch (error: IllegalArgumentException) {
                throw error
            } catch (error: Exception) {
                reconnect(now, "split transport unavailable: ${error.message}")
                return work + 1
            }
        }
        return work
    }

    private fun receive(
        peer: OrderDeliveryPeer,
        reply: SplitOrderDeliveryReply,
    ) {
        require(reply.role == peer.role && reply.lineage == peer.lineage) { "split peer role or lineage does not match" }
        // 자금이 잠근 다음 배치의 매칭만 먼저 넘어갈 수 있다. 현재 창에는 기존 스트림만 있다.
        if (peer === matching && reply.topologySha256 != configuration.topologySha256) {
            val next = preparedConfiguration()
            if (!isCurrentGeneration()) return
            require(
                configuration.policyPublicKey != null &&
                    next?.previousConfiguration?.resultTopologySha256 == configuration.resultTopologySha256 &&
                    next.topologySha256 == reply.topologySha256,
            ) { "split matching peer has no prepared successor" }
            matchingAdvanced = true
        } else {
            require(reply.topologySha256 == configuration.topologySha256 && (peer !== matching || !matchingAdvanced)) {
                "split peer topology does not match"
            }
        }
        val description = peer.description
        if (!peer.verified && description?.correlation == reply.correlationId) {
            require(reply.code == "DESCRIBED") { "unexpected split peer description: ${reply.code}" }
            if (reply.lifecycle != "RUNNING") {
                reconnect(nanoTime(), "split peer is not initialized: ${reply.lifecycle}")
                return
            }
            peer.verified = true
            peer.description = null
            return
        }
        if (!peer.verified) return
        if (peer === funds) onFundsReply(reply) else onMatchingReply(reply)
    }

    private fun offer(
        peer: OrderDeliveryPeer,
        frame: OrderDeliveryFrame,
        now: Long,
    ): Int {
        val result = peer.connection?.offer(frame.bytes) ?: return 0
        when {
            result > 0 -> {
                frame.accepted = true
            }

            result == Publication.NOT_CONNECTED || result == Publication.CLOSED || result == Publication.MAX_POSITION_EXCEEDED -> {
                reconnect(now, "split publication unavailable: $result")
            }

            result != Publication.BACK_PRESSURED && result != Publication.ADMIN_ACTION -> {
                throw IllegalStateException("unexpected split publication result: $result")
            }
        }
        return if (result > 0) 1 else 0
    }

    fun frame(
        command: SplitOrderDeliveryCommand,
        now: Long,
    ): OrderDeliveryFrame {
        val correlation = nextCorrelationId()
        return OrderDeliveryFrame(correlation, codec.encode(correlation, command), now)
    }

    private fun nextCorrelationId(): Long {
        check(nextCorrelation < Long.MAX_VALUE) { "split correlation sequence exhausted" }
        return nextCorrelation++
    }

    override fun close() {
        var failure: Throwable? = null
        for (peer in peers) {
            peer.epoch++
            for (resource in listOf(peer.attempt, peer.connection)) {
                try {
                    resource?.close()
                } catch (error: Throwable) {
                    val previous = failure
                    if (previous == null) failure = error
                    if (previous != null && previous !== error) previous.addSuppressed(error)
                }
            }
            peer.attempt = null
            peer.connection = null
            peer.description = null
            peer.verified = false
        }
        failure?.let { throw it }
    }
}
