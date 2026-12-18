package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.configuration.MatchingResultDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectAttempt
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnection
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryReply
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.Publication

/** 두 상대와의 연결·규격 확인·바이트 송신만 담당한다. 결과 순서와 정산 ACK의 의미는 Agent가 판단한다. */
class MatchingResultDeliveryTransport(
    private val configuration: SplitTradingConfiguration,
    fundsEndpoint: SplitOrderDeliveryEndpoint,
    matchingEndpoint: SplitOrderDeliveryEndpoint,
    private val limits: MatchingResultDeliveryLimits,
    private val connectionFactory: SplitResultDeliveryConnectionFactory,
    private val isCurrentGeneration: () -> Boolean,
    private val onFundsReply: (SplitResultDeliveryReply) -> Unit,
    private val onMatchingReply: (SplitResultDeliveryReply) -> Unit,
    private val onReconnectRequired: (Long, String, TradingServiceRole) -> Unit,
    private val nanoTime: () -> Long,
) : AutoCloseable {
    private class Peer(
        val endpoint: SplitOrderDeliveryEndpoint,
        val role: TradingServiceRole,
        val lineage: ClusterLineage,
    ) {
        var attempt: SplitResultDeliveryConnectAttempt? = null
        var connection: SplitResultDeliveryConnection? = null
        var openedAt = 0L
        var retryAt: Long? = null
        var lastKeepAlive = 0L
        var description: Frame? = null
        var verified = false
        var epoch = 0L
    }

    data class Frame(
        val correlation: Long,
        val bytes: ByteArray,
        val createdAt: Long,
        var accepted: Boolean = false,
    )

    private val codec = SplitResultDeliveryCodec(configuration.inputContractVersion, configuration.resultBatchCompressionEnabled)
    private val funds = Peer(fundsEndpoint, TradingServiceRole.FUNDS, configuration.fundsLineage)
    private val matching = Peer(matchingEndpoint, TradingServiceRole.MATCHING, configuration.matchingLineage)
    private var nextCorrelation = 1L
    private val currentStreams = configuration.matchingConfiguration.run { markets.mapTo(hashSetOf()) { resultStream(it.market.marketId) } }
    private val sharedStreams =
        configuration.previousConfiguration
            ?.matchingConfiguration
            ?.run { markets.map { resultStream(it.market.marketId) }.intersect(currentStreams) }
            .orEmpty()
    private var fundsAtCurrentConfiguration = false

    /** 이전 자금 구성에서는 소유 계보·epoch·최초 등록 버전까지 동일한 스트림만 전달한다. */
    fun acceptsResultStream(stream: MatchingResultStream): Boolean =
        funds.verified && stream in (if (fundsAtCurrentConfiguration) currentStreams else sharedStreams)

    val ready: Boolean get() = funds.verified && matchingReady
    val matchingReady: Boolean get() = matching.verified

    fun offerFunds(
        frame: Frame,
        now: Long,
    ): Int = offer(funds, frame, now)

    fun offerMatching(
        frame: Frame,
        now: Long,
    ): Int = offer(matching, frame, now)

    fun retryAfter(
        deadline: Long?,
        role: TradingServiceRole? = null,
    ) {
        if (role == null || role == funds.role) funds.retryAt = deadline
        if (role == null || role == matching.role) matching.retryAt = deadline
    }

    fun poll(now: Long): Int {
        var work = 0
        for (peer in listOf(funds, matching)) {
            if (!isCurrentGeneration()) break
            try {
                if (peer.connection == null && peer.attempt == null && peer.retryAt?.let { now - it >= 0 } != false) {
                    val epoch = ++peer.epoch
                    peer.openedAt = now
                    peer.attempt =
                        connectionFactory.begin(peer.endpoint, limits.attemptTimeoutNs) { reply ->
                            if (peer.epoch == epoch && isCurrentGeneration()) {
                                receive(peer, reply)
                            }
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
                        peer.description = newFrame(SplitResultDeliveryCommand.DescribePeer, now)
                        work++
                    } else if (now - peer.openedAt >= limits.attemptTimeoutNs) {
                        onReconnectRequired(now, "split result peer connection attempt timed out", peer.role)
                        work++
                        continue
                    }
                }
                val connection = peer.connection ?: continue
                if (connection.isClosed) {
                    onReconnectRequired(now, "split result peer connection closed", peer.role)
                    work++
                    continue
                }
                work += connection.poll()
                if (!isCurrentGeneration()) return work
                if (peer.connection !== connection) continue
                if (now - peer.lastKeepAlive >= limits.keepAliveNs) {
                    connection.keepAlive()
                    peer.lastKeepAlive = now
                    if (peer === funds && peer.verified && !fundsAtCurrentConfiguration && peer.description == null) {
                        peer.description = newFrame(SplitResultDeliveryCommand.DescribePeer, now)
                    }
                    work++
                }
                val description = peer.description
                if (description != null) {
                    if (now - description.createdAt >= limits.attemptTimeoutNs) {
                        onReconnectRequired(now, "split result peer description timed out", peer.role)
                        work++
                        continue
                    }
                    if (!description.accepted) work += offer(peer, description, now)
                }
            } catch (error: IllegalArgumentException) {
                throw error
            } catch (error: Exception) {
                onReconnectRequired(now, "split result transport unavailable: ${error.message}", peer.role)
                work++
            }
        }
        return work
    }

    private fun receive(
        peer: Peer,
        reply: SplitResultDeliveryReply,
    ) {
        require(reply.role == peer.role && reply.lineage == peer.lineage) { "split result peer role or lineage does not match" }
        val description = peer.description
        val describing = description?.correlation == reply.correlationId
        val predecessor =
            peer === funds && !fundsAtCurrentConfiguration &&
                reply.topologySha256 == configuration.previousConfiguration?.resultTopologySha256
        if (predecessor && configuration.policyPublicKey == null && describing && reply.code == "DESCRIBED") {
            onReconnectRequired(nanoTime(), "split result funds peer is preparing the new market configuration", peer.role)
            return
        }
        require(reply.topologySha256 == configuration.resultTopologySha256 || (predecessor && configuration.policyPublicKey != null)) {
            "split result peer topology does not match"
        }
        if (describing) {
            require(reply.code == "DESCRIBED") { "unexpected split result peer description: ${reply.code}" }
            if (reply.lifecycle != TradingLifecycle.RUNNING) {
                onReconnectRequired(nanoTime(), "split result peer is not initialized: ${reply.lifecycle}", peer.role)
                return
            }
            if (peer === funds && !predecessor) fundsAtCurrentConfiguration = true
            peer.verified = true
            peer.description = null
            return
        }
        if (!peer.verified) return
        if (peer === funds && !predecessor) fundsAtCurrentConfiguration = true
        if (peer === matching) onMatchingReply(reply) else onFundsReply(reply)
    }

    private fun offer(
        peer: Peer,
        frame: Frame,
        now: Long,
    ): Int {
        val result = peer.connection?.offer(frame.bytes) ?: return 0
        when {
            result > 0 -> {
                frame.accepted = true
            }

            result == Publication.NOT_CONNECTED || result == Publication.CLOSED || result == Publication.MAX_POSITION_EXCEEDED -> {
                onReconnectRequired(now, "split result publication unavailable: $result", peer.role)
            }

            result != Publication.BACK_PRESSURED && result != Publication.ADMIN_ACTION -> {
                throw IllegalStateException("unexpected split result publication result: $result")
            }
        }
        return if (result > 0) 1 else 0
    }

    fun newFrame(
        command: SplitResultDeliveryCommand,
        now: Long,
    ): Frame {
        check(nextCorrelation < Long.MAX_VALUE) { "split result correlation sequence exhausted" }
        val correlation = nextCorrelation++
        return Frame(correlation, codec.encode(correlation, command), now)
    }

    fun newCompactFrame(
        results: List<MatchingResultEnvelope>,
        byteLimit: Int,
        now: Long,
    ): Frame? {
        check(nextCorrelation < Long.MAX_VALUE) { "split result correlation sequence exhausted" }
        val bytes =
            codec.tryEncodeCompactBatch(
                nextCorrelation,
                results,
                byteLimit,
                allowMarket = configuration.compactMarketBatchesEnabled,
                allowCompactGtc32 = configuration.compactGtcResult32Enabled,
            ) ?: return null
        return Frame(nextCorrelation++, bytes, now)
    }

    override fun close() = close(null)

    fun close(role: TradingServiceRole?) {
        var failure: Throwable? = null
        for (peer in listOf(funds, matching)) {
            if (role != null && peer.role != role) continue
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
