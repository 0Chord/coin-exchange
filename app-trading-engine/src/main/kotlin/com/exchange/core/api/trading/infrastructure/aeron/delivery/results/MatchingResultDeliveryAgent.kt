package com.exchange.core.api.trading.infrastructure.aeron.delivery.results

import com.exchange.core.api.trading.infrastructure.aeron.configuration.MatchingResultDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.DeliveryWorker
import com.exchange.core.api.trading.infrastructure.aeron.delivery.MatchingResultSource
import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.MatchingResultDeliveryTransport.Frame
import com.exchange.core.api.trading.infrastructure.aeron.delivery.successorOf
import com.exchange.core.api.trading.infrastructure.aeron.transport.AeronSplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryReply
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.agrona.concurrent.IdleStrategy
import java.util.concurrent.TimeUnit

/**
 * 두 client의 connect/offer/poll/close를 한 스레드가 소유한다. 결과·금융 상태를 직접 변경하지 않고,
 * 자금 로그의 정산 확인을 매칭 로그에 되돌린다. 로컬 cursor와 전송 자료는 복구 원본이 아니다.
 */
class MatchingResultDeliveryAgent(
    configuration: SplitTradingConfiguration,
    internal val source: MatchingResultSource,
    private val fundsEndpoint: SplitOrderDeliveryEndpoint,
    private val matchingEndpoint: SplitOrderDeliveryEndpoint,
    private val limits: MatchingResultDeliveryLimits = configuration.resultDeliveryLimits,
    private val connectionFactory: SplitResultDeliveryConnectionFactory = AeronSplitResultDeliveryConnectionFactory,
    onFailure: (Throwable) -> Unit = {},
    private val nanoTime: () -> Long = System::nanoTime,
) : DeliveryWorker("matching-result-delivery", limits.shutdownTimeoutMs, onFailure) {
    private var configuration = configuration
    private var transport: MatchingResultDeliveryTransport = openTransport()
    private var window: ResultSettlementWindow = openWindow()

    private fun openTransport() =
        MatchingResultDeliveryTransport(
            configuration = configuration,
            fundsEndpoint = fundsEndpoint,
            matchingEndpoint = matchingEndpoint,
            limits = limits,
            connectionFactory = connectionFactory,
            isCurrentGeneration = ::isCurrentGeneration,
            onFundsReply = ::receiveFunds,
            onMatchingReply = ::receiveMatching,
            onReconnectRequired = ::reconnect,
            nanoTime = nanoTime,
        )

    private fun openWindow() = ResultSettlementWindow(configuration, source, limits, transport, nanoTime, ::failDelivery, ::reconnect)

    private var expiryRequest: Frame? = null
    private var retryExpiryAt: Long? = null
    override val passive: Boolean get() = configuration.directResultReads && window.generation == null
    internal val inFlightEntries: Int get() = window.inFlightEntries

    init {
        require(limits == configuration.resultDeliveryLimits) { "실제 결과 전송 한도는 복구 설정에 결속한 한도와 같아야 합니다" }
        limits.requireCompatible(configuration)
        require(fundsEndpoint.clusterId != matchingEndpoint.clusterId) { "split peers must have different cluster IDs" }
        require(fundsEndpoint.driverDirectory == matchingEndpoint.driverDirectory) { "delivery clients must reuse the node driver" }
        require(fundsEndpoint.egressEndpoint != matchingEndpoint.egressEndpoint || fundsEndpoint.egressEndpoint.endsWith(":0")) {
            "delivery clients cannot bind the same response port"
        }
    }

    fun start(): MatchingResultDeliveryAgent = apply { startWorker() }

    private fun isCurrentGeneration() = window.generation != null && source.activeResultGeneration() == window.generation

    private fun receiveFunds(reply: SplitResultDeliveryReply) = window.receiveFunds(reply)

    override fun flushAcknowledgements(idle: IdleStrategy) {
        val flushNs = minOf(limits.attemptTimeoutNs, TimeUnit.MILLISECONDS.toNanos((limits.shutdownTimeoutMs - 200).coerceAtLeast(0)))
        val started = nanoTime()
        while (!Thread.currentThread().isInterrupted && isCurrentGeneration() &&
            nanoTime() - started < flushNs
        ) {
            if (!transport.ready) break
            transport.poll(nanoTime())
            window.recordSettlementAck(nanoTime(), force = true)
            if (window.acknowledgementsFlushed) break
            idle.idle()
        }
    }

    override fun processCycle(): Int {
        val active = source.activeResultGeneration()
        if (active != window.generation) {
            clearGeneration()
            if (active != null) {
                val next = source.successorOf(configuration)
                if (next != null) {
                    require(next.matchingLineage == configuration.matchingLineage)
                    limits.requireCompatible(next)
                    configuration = next
                    transport = openTransport()
                    window = openWindow()
                }
            }
            window.startGeneration(active)
        }
        if (active == null || isStopping) return 0
        val now = nanoTime()
        var work = transport.poll(now)
        if (source.activeResultGeneration() != window.generation) {
            clearGeneration()
            return work
        }
        work += confirmDueExpirations(active, now)
        if (!transport.ready) return work
        if (window.timedOut(now)) {
            reconnect(now, "split result request attempt timed out")
            return work + 1
        }
        return work + window.transfer(now)
    }

    private fun confirmDueExpirations(
        active: Long,
        now: Long,
    ): Int {
        if (!transport.matchingReady) return 0
        val deadline = source.expirationDeadline(active) ?: return 0
        if (deadline > System.currentTimeMillis() || retryExpiryAt?.let { now - it < 0 } == true) return 0
        var request = expiryRequest
        if (request == null || now - request.createdAt >= limits.attemptTimeoutNs) {
            request = transport.newFrame(SplitResultDeliveryCommand.ExpireDue, now)
            expiryRequest = request
        }
        return if (request.accepted) 0 else transport.offerMatching(request, now)
    }

    private fun receiveMatching(reply: SplitResultDeliveryReply) {
        if (expiryRequest?.correlation == reply.correlationId) {
            expiryRequest = null
            retryExpiryAt = nanoTime() + limits.busyMaxDelayNs
            return
        }
        window.receiveRecordedAck(reply)
    }

    private fun reconnect(
        now: Long,
        reason: String,
        role: TradingServiceRole? = null,
    ) {
        diagnostic = reason
        transport.close(role)
        if (role != TradingServiceRole.FUNDS) expiryRequest = null
        val deadline = now + limits.reconnectDelayNs
        window.retryAt(deadline)
        transport.retryAfter(deadline, role)
    }

    override fun clearGeneration() {
        expiryRequest = null
        retryExpiryAt = null
        window.clear()
        transport.retryAfter(null)
        transport.close()
    }
}
