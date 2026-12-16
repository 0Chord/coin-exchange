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
    private var owner: Thread? = null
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
        check(thread == null && owner == null && !stopping.get()) { "delivery worker has already started or stopped" }
        thread =
            Thread(::run, name).also {
                it.isDaemon = true
                it.start()
            }
    }

    fun wake() = LockSupport.unpark(thread)

    fun doWork(): Int {
        val current = Thread.currentThread()
        if (owner == null) owner = current
        check(owner === current) { "delivery clients have one thread owner" }
        return processCycle()
    }

    private fun run() {
        val idle = TradingAeronRuntime.idleStrategy()
        try {
            while (!stopping.get()) {
                val work = doWork()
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
        stopping.set(true)
        val worker = thread
        if (worker == null) {
            check(owner == null || owner === Thread.currentThread()) { "only the delivery owner can close its clients" }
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
