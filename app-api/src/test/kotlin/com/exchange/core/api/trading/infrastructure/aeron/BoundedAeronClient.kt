package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded.BoundedAeronTransport
import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.common.UserId
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.TradingClusterManifest
import io.aeron.Publication
import java.util.concurrent.TimeUnit

internal class BoundedAeronClient(
    config: DevelopmentFundingSettings,
    onResponse: (BoundedTradingReply) -> Unit = {},
) : AutoCloseable {
    private val resultTimeoutMs = config.resultTimeoutMs
    private val codec = BoundedTradingCodec()
    private val stateCodec = BoundedTradingStateCodec()
    private var expectedCorrelation: Long? = null
    private var received: BoundedTradingReply? = null
    private var nextCorrelation = 1L
    private val transport =
        BoundedAeronTransport(
            config.runRoot,
            config.ingressEndpoints,
            "${config.advertisedHost}:0",
            config.startupTimeoutMs,
            config.keepAliveMs,
        ) { reply ->
            if (reply.correlationId == expectedCorrelation) received = reply
            onResponse(reply)
        }

    fun offer(
        correlationId: Long,
        command: BoundedTradingCommand,
    ): Long = transport.offer(codec.encode(correlationId, command))

    fun poll(): Int = transport.poll()

    fun request(command: BoundedTradingCommand): BoundedTradingReply {
        check(expectedCorrelation == null) { "finish the previous request before starting another" }
        val correlation = nextCorrelation.also { nextCorrelation = Math.addExact(it, 1) }
        val bytes = codec.encode(correlation, command)
        expectedCorrelation = correlation
        received = null
        var accepted = false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(resultTimeoutMs)
        val idle = TradingAeronRuntime.idleStrategy()
        try {
            while (System.nanoTime() - deadline < 0 && transport.isConnected) {
                if (!accepted) {
                    val result = transport.offer(bytes)
                    if (result > 0) {
                        accepted = true
                    } else if (result == Publication.CLOSED || result == Publication.MAX_POSITION_EXCEEDED) {
                        break
                    }
                }
                idle.idle(poll())
                received?.let { return it }
            }
            throw BoundedResponseUnconfirmedException(accepted)
        } finally {
            expectedCorrelation = null
            received = null
        }
    }

    fun initialize(manifest: TradingClusterManifest) = request(BoundedTradingCommand.Initialize(stateCodec.encodeManifest(manifest)))

    fun fund(command: DevelopmentBalanceCommandPayload) = request(BoundedTradingCommand.Funding(command))

    fun admit(
        token: RequestToken,
        intent: OrderIntent,
    ) = request(BoundedTradingCommand.Admit(token, intent))

    fun acknowledge(
        userId: UserId,
        channel: Int,
        epoch: Long,
        through: Long,
    ) = request(BoundedTradingCommand.Acknowledge(userId, channel, epoch, through))

    fun rotate(
        userId: UserId,
        channel: Int,
        expectedEpoch: Long,
    ) = request(BoundedTradingCommand.Rotate(userId, channel, expectedEpoch))

    fun progress() = request(BoundedTradingCommand.Progress)

    fun quarantine(
        position: Long,
        reason: String,
    ) = request(BoundedTradingCommand.Quarantine(position, reason))

    override fun close() = transport.close()
}
