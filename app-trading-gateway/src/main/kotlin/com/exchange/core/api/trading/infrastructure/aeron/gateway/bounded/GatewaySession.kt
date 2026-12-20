package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.BoundedGatewayTransport
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.HttpOrderRecoveryGate
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import org.slf4j.Logger
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 접수 가능 여부, 아직 전송하지 않은 요청과 리더 임기에 종속된 전송 결과를 함께 관리한다. */
internal class GatewaySession(
    private val settings: AeronGatewaySettings,
    private val recoveryGate: HttpOrderRecoveryGate?,
    private val completions: GatewayCompletions,
    private val logger: Logger,
) {
    val queue = ArrayBlockingQueue<PendingGatewayCall<*>>(settings.queueCapacity)
    val inFlight = linkedMapOf<Long, PendingGatewayCall<*>>()
    private val admissionLock = Any()

    @Volatile var closing = false
        private set

    @Volatile var shutdown: GatewayDrain? = null
        private set

    @Volatile private var available = false

    @Volatile private var observedFundsTerm: Long? = null

    private var unconfirmedSend = false
    var unconfirmedPriorTerm = false
        private set
    private var nextCorrelation = 1L

    fun nextCorrelationId(): Long = nextCorrelation.also { nextCorrelation = Math.addExact(it, 1) }

    fun <T> enqueue(pending: PendingGatewayCall<T>): CompletableFuture<T> {
        synchronized(admissionLock) {
            val tokenChange = pending is PendingGatewayCall.Control && pending.command != BoundedTradingCommand.Progress
            val needsRecoveryApproval = pending.isOrderOrCancellation || (recoveryGate?.protectTokenChanges == true && tokenChange)
            val recovery = if (needsRecoveryApproval) recoveryGate?.current else null
            if (closing || shutdown != null || !available) {
                pending.result.completeExceptionally(BoundedGatewayException("GATEWAY_UNAVAILABLE", false))
            } else if (recovery != null && !recovery.isReadyFor(observedFundsTerm)) {
                pending.result.completeExceptionally(BoundedGatewayException(recovery.refusalReason, false))
            } else if (!completions.reserve()) {
                pending.result.completeExceptionally(BoundedGatewayException("QUEUE_FULL", false))
            } else {
                pending.recoveryApproval = recovery
                if (!queue.offer(pending)) {
                    completions.release()
                    pending.result.completeExceptionally(BoundedGatewayException("QUEUE_FULL", false))
                }
            }
        }
        return pending.result
    }

    fun acceptRequests(client: BoundedGatewayTransport) {
        synchronized(admissionLock) {
            observeFundsTerm(client)
            available = !closing && shutdown == null
        }
    }

    fun loseConnection() {
        synchronized(admissionLock) {
            available = false
            observedFundsTerm = null
        }
        shutdown?.let { finishShutdown(it, TradingDrainOutcome.UNCONFIRMED) }
        retireTerm()
        failTransportRequests()
    }

    fun stopAccepting() {
        synchronized(admissionLock) { available = false }
        shutdown?.let { finishShutdown(it, TradingDrainOutcome.UNCONFIRMED) }
    }

    fun closeUnlessDraining() {
        synchronized(admissionLock) {
            if (shutdown == null) {
                closing = true
                available = false
            }
        }
    }

    fun expireRequests(now: Long): Int {
        var work = 0
        val iterator = inFlight.values.iterator()
        while (iterator.hasNext()) {
            val pending = iterator.next()
            if (now - pending.deadline >= 0) {
                iterator.remove()
                if (pending.isOrderOrCancellation) unconfirmedSend = true
                completions.complete(pending, null, BoundedGatewayException("RESULT_UNCONFIRMED", true))
                work++
            }
        }
        return work
    }

    fun failTransportRequests() {
        inFlight.values.forEach { completions.complete(it, null, BoundedGatewayException("RESULT_UNCONFIRMED", true)) }
        inFlight.clear()
        while (true) {
            val pending = queue.poll() ?: break
            completions.complete(pending, null, BoundedGatewayException("GATEWAY_UNAVAILABLE", false))
        }
    }

    fun finishShutdown(
        stopping: GatewayDrain,
        outcome: TradingDrainOutcome,
    ) {
        if (!stopping.finished.compareAndSet(false, true)) return
        closing = true
        val result =
            if (System.nanoTime() - stopping.deadline >= 0) {
                TradingDrainOutcome.TIMED_OUT
            } else {
                outcome
            }
        logger.info("거래 종료 결과={} 대상 순번={} 정산 순번={}", result, stopping.target, stopping.settled)
        stopping.result.complete(result)
    }

    internal fun beginShutdown(): CompletableFuture<TradingDrainOutcome> =
        synchronized(admissionLock) {
            shutdown?.let { return it.result }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.drainTimeoutMs)
            val stopping = GatewayDrain(deadline, observedFundsTerm)
            shutdown = stopping
            if (closing || !available) finishShutdown(stopping, TradingDrainOutcome.UNCONFIRMED)
            stopping.result
        }

    fun observeFundsTerm(client: BoundedGatewayTransport) {
        val leadershipTerm = client.leadershipTermId
        if (observedFundsTerm == leadershipTerm) return
        retireTerm()
        observedFundsTerm = leadershipTerm
    }

    private fun retireTerm() {
        if (unconfirmedSend || inFlight.values.any { it.isOrderOrCancellation }) unconfirmedPriorTerm = true
        unconfirmedSend = false
    }
}
