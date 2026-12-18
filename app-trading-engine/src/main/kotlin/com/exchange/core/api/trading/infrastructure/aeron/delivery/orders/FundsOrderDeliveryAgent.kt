package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.api.trading.infrastructure.aeron.configuration.FundsOrderDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.DeliveryWorker
import com.exchange.core.api.trading.infrastructure.aeron.delivery.FundsDispatchSource
import com.exchange.core.api.trading.infrastructure.aeron.delivery.successorOf
import com.exchange.core.api.trading.infrastructure.aeron.transport.AeronSplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import org.agrona.concurrent.IdleStrategy
import java.util.concurrent.TimeUnit

/**
 * 두 client와 연결 시도를 한 스레드가 소유한다. 복구 원본은 항상 자금 로그에 있고,
 * 이 객체의 cursor·batch·correlation은 세대 변경이나 재연결 때 버릴 수 있다.
 */
class FundsOrderDeliveryAgent(
    configuration: SplitTradingConfiguration,
    internal val source: FundsDispatchSource,
    private val fundsEndpoint: SplitOrderDeliveryEndpoint,
    private val matchingEndpoint: SplitOrderDeliveryEndpoint,
    private val limits: FundsOrderDeliveryLimits = configuration.orderDeliveryLimits(),
    private val connectionFactory: SplitOrderDeliveryConnectionFactory = AeronSplitOrderDeliveryConnectionFactory,
    onFailure: (Throwable) -> Unit = {},
    private val nanoTime: () -> Long = System::nanoTime,
) : DeliveryWorker("funds-order-delivery", limits.shutdownTimeoutMs, onFailure) {
    internal var configuration = configuration
        private set
    private var transport: FundsOrderDeliveryTransport = openTransport()
    private var window: OrderDispatchWindow = openWindow()

    private fun openTransport() =
        FundsOrderDeliveryTransport(
            configuration,
            fundsEndpoint,
            matchingEndpoint,
            limits,
            connectionFactory,
            ::isCurrentGeneration,
            ::receiveSourceAck,
            ::receiveMatching,
            ::reconnect,
            nanoTime,
            { source.preparedConfiguration },
        )

    private fun openWindow() = OrderDispatchWindow(configuration, source, limits, transport, nanoTime, ::failDelivery)

    internal val matchingEpoch: Long get() = transport.matchingEpoch
    override val passive: Boolean get() = configuration.directResultReads && window.generation == null

    init {
        require(limits == configuration.orderDeliveryLimits()) { "실제 전송 한도는 복구 설정에 결속한 한도와 같아야 합니다" }
        require(fundsEndpoint.clusterId != matchingEndpoint.clusterId) { "split peers must have different cluster IDs" }
        require(fundsEndpoint.driverDirectory == matchingEndpoint.driverDirectory) { "delivery clients must reuse the node driver" }
        require(fundsEndpoint.egressEndpoint != matchingEndpoint.egressEndpoint || fundsEndpoint.egressEndpoint.endsWith(":0")) {
            "delivery clients cannot bind the same response port"
        }
    }

    fun start(): FundsOrderDeliveryAgent = apply { startWorker() }

    private fun isCurrentGeneration() = window.isCurrentGeneration()

    private fun receiveSourceAck(reply: SplitOrderDeliveryReply) = window.receiveSourceAck(reply)

    private fun receiveMatching(reply: SplitOrderDeliveryReply) = window.receiveMatching(reply)

    override fun flushAcknowledgements(idle: IdleStrategy) {
        val flushNs = minOf(limits.attemptTimeoutNs, TimeUnit.MILLISECONDS.toNanos((limits.shutdownTimeoutMs - 200).coerceAtLeast(0)))
        val deadline = nanoTime() + flushNs
        while (!Thread.currentThread().isInterrupted && window.isCurrentGeneration() &&
            nanoTime() - deadline < 0
        ) {
            if (!transport.ready) break
            transport.poll(nanoTime())
            window.flushAck(nanoTime(), force = true)
            if (window.acknowledgementsFlushed) break
            idle.idle()
        }
    }

    override fun processCycle(): Int {
        val active = source.activeGeneration()
        if (active != window.generation) {
            clearGeneration()
            if (active != null) {
                val next = source.successorOf(configuration)
                if (next != null) {
                    configuration = next.forMatching(configuration.matchingLineage)
                    require(limits == configuration.orderDeliveryLimits())
                    transport = openTransport()
                    window = openWindow()
                }
            }
            window.startGeneration(active)
        }
        if (active == null || isStopping) return 0
        val now = nanoTime()
        val work = transport.poll(now)
        if (source.activeGeneration() != window.generation) {
            clearGeneration()
            return work
        }
        if (!transport.ready) return work
        if (window.timedOut(now)) {
            reconnect(now, "split request attempt timed out")
            return work + 1
        }
        return work + window.transfer(now)
    }

    private fun reconnect(
        now: Long,
        reason: String,
    ) {
        diagnostic = reason
        transport.close()
        val deadline = now + limits.reconnectDelayNs
        window.retryAt(deadline)
        transport.retryAfter(deadline)
    }

    override fun clearGeneration() {
        window.clear()
        transport.retryAfter(null)
        transport.close()
    }
}
