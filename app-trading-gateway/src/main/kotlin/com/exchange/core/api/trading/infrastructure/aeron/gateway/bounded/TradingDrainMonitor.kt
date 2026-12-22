package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.BoundedGatewayTransport
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.trading.request.execution.TradingLifecycle
import io.aeron.Publication
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit

internal class TradingDrainMonitor(
    private val session: GatewaySession,
    private val settings: AeronGatewaySettings,
    private val completions: GatewayCompletions,
    private val commandEncoder: (Long, BoundedTradingCommand) -> ByteArray,
) {
    fun checkShutdownConnection(
        stopping: GatewayDrain,
        client: BoundedGatewayTransport,
        now: Long,
    ): Boolean {
        if (now - stopping.deadline >= 0) {
            session.finishShutdown(stopping, TradingDrainOutcome.TIMED_OUT)
            return false
        }
        val term = client.leadershipTermId
        if (term == null || stopping.term != term || session.unconfirmedPriorTerm) {
            session.finishShutdown(stopping, TradingDrainOutcome.UNCONFIRMED)
            return false
        }
        return true
    }

    fun advanceShutdown(
        stopping: GatewayDrain,
        client: BoundedGatewayTransport,
    ): Int {
        val now = System.nanoTime()
        if (!checkShutdownConnection(stopping, client, now) || session.queue.isNotEmpty()) return 0
        if (!completions.idle) return 0

        val pending = stopping.progress
        if (pending != null) {
            stopping.progress = null
            stopping.nextPollAt = now + TimeUnit.MILLISECONDS.toNanos(20)
            val reply =
                try {
                    pending.result.getNow(null)
                } catch (_: CompletionException) {
                    return 1
                }
            assessShutdownProgress(stopping, checkNotNull(reply))
            return 1
        }
        if (stopping.nextPollAt?.let { now - it < 0 } == true) return 0

        val remainingNs = stopping.deadline - now
        val readTimeoutNs = minOf(remainingNs, TimeUnit.MILLISECONDS.toNanos(settings.resultTimeoutMs))
        val progress = PendingGatewayCall.Control(BoundedTradingCommand.Progress, now + readTimeoutNs)
        progress.correlation = session.nextCorrelationId()
        val bytes = commandEncoder(progress.correlation, progress.command)
        if (stopping.hasEnded()) return 0
        val offered = client.offer(bytes)
        when {
            offered > 0 -> {
                check(completions.reserve())
                session.inFlight[progress.correlation] = progress
                stopping.progress = progress
                return 1
            }

            offered == Publication.BACK_PRESSURED || offered == Publication.ADMIN_ACTION -> {
                stopping.nextPollAt = now + TimeUnit.MILLISECONDS.toNanos(20)
            }

            else -> {
                session.finishShutdown(stopping, TradingDrainOutcome.UNCONFIRMED)
            }
        }
        return 0
    }

    private fun assessShutdownProgress(
        stopping: GatewayDrain,
        reply: BoundedTradingReply,
    ) {
        if (reply.code != "PROGRESS" || reply.lifecycle != TradingLifecycle.RUNNING.name || reply.markets.isEmpty()) {
            session.finishShutdown(stopping, TradingDrainOutcome.UNCONFIRMED)
            return
        }
        val issued = mutableMapOf<String, Long>()
        val settled = mutableMapOf<String, Long>()
        for (market in reply.markets) {
            val marketIssued = market.dispatchIssued
            val marketSettled = market.settledDispatchThrough
            if (marketIssued == null || marketSettled == null || marketSettled !in 0..marketIssued || market.marketId in issued) {
                session.finishShutdown(stopping, TradingDrainOutcome.UNCONFIRMED)
                return
            }
            issued[market.marketId] = marketIssued
            settled[market.marketId] = marketSettled
        }
        val target = stopping.target ?: issued
        if (target.keys != issued.keys || target.any { (market, through) -> issued.getValue(market) < through }) {
            session.finishShutdown(stopping, TradingDrainOutcome.UNCONFIRMED)
            return
        }
        stopping.target = target
        stopping.settled = settled
        if (target.all { (market, through) -> settled.getValue(market) >= through }) {
            session.finishShutdown(stopping, TradingDrainOutcome.COMPLETED)
        }
    }
}
