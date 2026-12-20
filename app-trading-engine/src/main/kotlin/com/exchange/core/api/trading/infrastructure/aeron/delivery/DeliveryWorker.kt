package com.exchange.core.api.trading.infrastructure.aeron.delivery

import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import org.agrona.concurrent.IdleStrategy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** 서비스 스레드와 따로 동작하며, 연결과 대기 요청에 접근하는 스레드를 하나로 제한한다. */
abstract class DeliveryWorker(
    private val name: String,
    private val shutdownTimeoutMs: Long,
    private val onFailure: (Throwable) -> Unit,
) : AutoCloseable {
    @Volatile private var thread: Thread? = null

    @Volatile private var manualOwner: Thread? = null
    private val stopping = AtomicBoolean()
    private val failureRef = AtomicReference<Throwable?>()
    val failure: Throwable? get() = failureRef.get()

    @Volatile var diagnostic: String? = null
        protected set

    protected abstract val passive: Boolean
    protected val isStopping: Boolean get() = stopping.get()

    protected abstract fun processCycle(): Int

    protected abstract fun flushAcknowledgements(idle: IdleStrategy)

    protected abstract fun clearGeneration()

    protected fun failDelivery(reason: String) {
        diagnostic = reason
        report(IllegalStateException(reason))
    }

    @Synchronized
    protected fun startWorker() {
        check(thread == null && manualOwner == null && !stopping.get()) { "delivery worker has already started or stopped" }
        val worker = Thread(::run, name).apply { isDaemon = true }
        thread = worker
        try {
            worker.start()
        } catch (error: Throwable) {
            thread = null
            throw error
        }
    }

    fun wake() = LockSupport.unpark(thread)

    fun doWork(): Int {
        if (stopping.get()) return 0
        val current = Thread.currentThread()
        if (manualOwner !== current) claimManualOwnership(current)
        return processCycle()
    }

    @Synchronized
    private fun claimManualOwnership(current: Thread) {
        check(!stopping.get() && thread == null && manualOwner == null) { "delivery clients have one thread owner" }
        manualOwner = current
    }

    private fun run() {
        val idle = TradingAeronRuntime.idleStrategy()
        try {
            while (!stopping.get()) {
                val work = processCycle()
                if (passive && work == 0) {
                    LockSupport.parkNanos(this, TradingAeronRuntime.FOLLOWER_RECHECK_NS)
                } else {
                    idle.idle(work)
                }
            }
            flushAcknowledgements(idle)
        } catch (error: Throwable) {
            report(error)
        } finally {
            try {
                clearGeneration()
            } catch (error: Throwable) {
                report(error)
            }
        }
    }

    private fun report(error: Throwable) {
        if (failureRef.compareAndSet(null, error)) onFailure(error)
    }

    override fun close() {
        val worker =
            synchronized(this) {
                check(manualOwner == null || manualOwner === Thread.currentThread()) { "only the delivery owner can close its clients" }
                if (stopping.getAndSet(true) && thread == null) return
                thread
            }
        if (worker == null) {
            clearGeneration()
        } else if (worker !== Thread.currentThread()) {
            LockSupport.unpark(worker)
            val firstWaitMs = (shutdownTimeoutMs - 100).coerceAtLeast(1)
            worker.join(firstWaitMs)
            if (worker.isAlive) {
                worker.interrupt()
                val remainingMs = shutdownTimeoutMs - firstWaitMs
                if (remainingMs > 0) worker.join(remainingMs)
            }
            check(!worker.isAlive) { "delivery worker did not stop within its shutdown bound" }
        }
    }
}
