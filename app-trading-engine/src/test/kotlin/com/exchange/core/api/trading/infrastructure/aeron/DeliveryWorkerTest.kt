package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.delivery.DeliveryWorker
import org.agrona.concurrent.IdleStrategy
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeliveryWorkerTest {
    @Test
    fun `두 스레드가 처음 수동 실행을 동시에 시도해도 한 스레드만 처리하고 닫는다`() {
        val worker = Worker()
        val start = CyclicBarrier(2)
        val finished = CountDownLatch(2)
        Executors.newFixedThreadPool(2).use { executor ->
            val contenders =
                List(2) {
                    executor.submit<Boolean> {
                        start.await(5, TimeUnit.SECONDS)
                        val cycle = runCatching { worker.doWork() }
                        finished.countDown()
                        assertTrue(finished.await(5, TimeUnit.SECONDS))
                        if (cycle.isSuccess) {
                            assertEquals(1, cycle.getOrThrow())
                            worker.close()
                        } else {
                            assertTrue(cycle.exceptionOrNull() is IllegalStateException)
                        }
                        cycle.isSuccess
                    }
                }
            assertEquals(1, contenders.count { it.get(10, TimeUnit.SECONDS) })
        }
        assertEquals(1, worker.cycles.get())
        assertEquals(1, worker.closed.get())
    }

    @Test
    fun `수동 실행은 한 스레드만 허용하고 종료한 뒤에는 연결을 다시 열지 않는다`() {
        val worker = Worker()
        worker.use {
            assertEquals(1, worker.doWork())
            val stranger =
                CompletableFuture.runAsync {
                    assertFailsWith<IllegalStateException> { worker.doWork() }
                    assertFailsWith<IllegalStateException> { worker.close() }
                }
            stranger.get(5, TimeUnit.SECONDS)
            assertFailsWith<IllegalStateException> { worker.start() }
            assertEquals(1, worker.doWork())
        }
        assertEquals(0, worker.doWork())
        worker.close()
        assertEquals(2, worker.cycles.get())
        assertEquals(1, worker.closed.get())
    }

    @Test
    fun `시작 직후부터 백그라운드 스레드가 전송을 독점한다`() {
        val worker = Worker()
        worker.use {
            worker.start()
            assertFailsWith<IllegalStateException> { worker.doWork() }
            assertTrue(worker.entered.await(5, TimeUnit.SECONDS))
            assertFailsWith<IllegalStateException> { worker.start() }
        }
        assertNull(worker.failure)
        assertEquals(1, worker.closed.get())
    }

    private class Worker : DeliveryWorker("delivery-test", 2_000, { throw it }) {
        val cycles = AtomicInteger()
        val closed = AtomicInteger()
        val entered = CountDownLatch(1)
        override val passive = true

        fun start() = startWorker()

        override fun processCycle(): Int {
            cycles.incrementAndGet()
            entered.countDown()
            return 1
        }

        override fun flushAcknowledgements(idle: IdleStrategy) = Unit

        override fun clearGeneration() {
            closed.incrementAndGet()
        }
    }
}
