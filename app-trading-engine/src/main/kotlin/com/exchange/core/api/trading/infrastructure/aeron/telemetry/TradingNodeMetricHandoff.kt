package com.exchange.core.api.trading.infrastructure.aeron.telemetry

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * 서비스 작성자 한 개가 기본 타입 값으로 채운 슬롯을 게시하고, worker 한 개가 원래 meter를 호출한다.
 * 용량은 고정한다. 전달 큐가 가득 찼거나 닫혔으면 false를 반환해 producer가 같은 표본을 동기로 기록한다.
 * 요청 식별자·금융 상태·callback 객체는 보관하지 않는다.
 */
internal class TradingNodeMetricHandoff(
    private val capacity: Int,
    private val record: (TradingNodeCallbackKind, LongArray, Int, Int, Int) -> Unit,
    private val failed: () -> Unit,
    private val fatal: (Error) -> Unit,
) : AutoCloseable {
    private class Slot {
        var kind = TradingNodeCallbackKind.UNKNOWN
        val durations = LongArray(TradingNodePhase.entries.size)
        var executionAttempts = 0
        var replyAttempts = 0
        var timingErrors = 0
    }

    private val slots: Array<Slot>
    private val published = AtomicLong()
    private val consumed = AtomicLong()
    private val closing = AtomicBoolean()
    private val terminated = AtomicBoolean()
    private val producer = AtomicReference<Thread?>()
    private val producerActive = AtomicInteger()

    // 바인딩한 producer만 이 값을 쓴다. 원자적 게시 구간은 다른 스레드에서도 계속 볼 수 있다.
    private var producerPosition = 0L
    private var producerSlotIndex = 0
    private val worker: Thread

    init {
        require(capacity in 1..65_536)
        slots = Array(capacity) { Slot() }
        worker = Thread(::consume, "trading-node-metrics").apply { isDaemon = true }
        worker.start()
    }

    fun offer(
        kind: TradingNodeCallbackKind,
        durations: LongArray,
        executionAttempts: Int,
        replyAttempts: Int,
        timingErrors: Int,
    ): Boolean {
        val current = Thread.currentThread()
        var owner = producer.get()
        if (owner == null) {
            producer.compareAndSet(null, current)
            owner = producer.get()
        }
        if (owner !== current || !producerActive.compareAndSet(0, 1)) {
            return false
        }
        try {
            if (closing.get() || terminated.get()) return false
            val next = producerPosition
            if (next - consumed.get() >= capacity) return false
            val slot = slots[producerSlotIndex]
            durations.copyInto(slot.durations)
            slot.kind = kind
            slot.executionAttempts = executionAttempts
            slot.replyAttempts = replyAttempts
            slot.timingErrors = timingErrors
            published.lazySet(next + 1)
            producerPosition = next + 1
            producerSlotIndex++
            if (producerSlotIndex == capacity) producerSlotIndex = 0
            if (next == consumed.get()) LockSupport.unpark(worker)
            return true
        } finally {
            producerActive.set(0)
        }
    }

    fun awaitRecorded() {
        val target = published.get()
        val started = System.nanoTime()
        while (consumed.get() < target) {
            check(!terminated.get() && System.nanoTime() - started < WAIT_NS) { "노드 메트릭 기록을 완료하지 못했습니다" }
            LockSupport.unpark(worker)
            LockSupport.parkNanos(10_000L)
        }
    }

    /** 종료 중 마지막 쓰기가 들어올 수 있다. 작성자가 모두 빠진 뒤 한 번 더 읽는다. */
    private fun consume() {
        var next = 0L
        var slotIndex = 0
        try {
            while (true) {
                if (next < published.get()) {
                    val slot = slots[slotIndex]
                    record(slot.kind, slot.durations, slot.executionAttempts, slot.replyAttempts, slot.timingErrors)
                    next++
                    slotIndex++
                    if (slotIndex == capacity) slotIndex = 0
                    consumed.lazySet(next)
                } else {
                    if (closing.get() && producerActive.get() == 0 && consumed.get() == published.get()) return
                    LockSupport.parkNanos(100_000L)
                }
            }
        } catch (error: Error) {
            try {
                failed()
            } catch (markingFailure: Throwable) {
                if (markingFailure !== error) error.addSuppressed(markingFailure)
            }
            fatal(error)
        } catch (_: Exception) {
            failed()
        } finally {
            terminated.set(true)
        }
    }

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        LockSupport.unpark(worker)
        worker.join(TimeUnit.NANOSECONDS.toMillis(WAIT_NS))
        check(!worker.isAlive && consumed.get() == published.get()) { "노드 메트릭 worker 종료 또는 drain을 완료하지 못했습니다" }
    }

    private companion object {
        val WAIT_NS = TimeUnit.SECONDS.toNanos(5)
    }
}
