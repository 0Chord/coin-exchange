package com.exchange.core.matching.result

import com.exchange.core.common.OrderId
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.order.Side
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MatchingHistoryReleaseTest : MatchingResultTestFixture() {
    @Test
    fun `engine refuses active identity release and preserves market sequence after terminal release`() {
        val engine = MatchingEngine()
        val sell = submit("S", "seller", Side.SELL, 90, 1)
        engine.process(sell)
        assertFailsWith<IllegalStateException> { engine.releaseTerminalOrderIdentity(market, sell.orderId) }
        assertFailsWith<IllegalArgumentException> { engine.process(sell) }
        engine.process(submit("B", "buyer", Side.BUY, 100, 1))
        engine.releaseTerminalOrderIdentity(market, sell.orderId)
        engine.releaseTerminalOrderIdentity(market, OrderId("B"))
        assertEquals(2L, engine.lastEngineSequence(market))
        assertTrue(engine.restingOrders(market).isEmpty())
    }

    @Test
    fun `result release verifies identity without resetting event sequence and restore validates historical shape`() {
        val state = prepared()
        val original = state.find(market, "C1")!!
        assertFailsWith<IllegalArgumentException> { state.releaseHistory(market, "C1", OrderId("S2")) }
        assertFalse(state.isBlocked)
        assertEquals(original, state.find(market, "C1"))
        state.releaseHistory(market, "C1", OrderId("S1"))
        state.releaseHistory(market, "C1", OrderId("S1"))
        assertFalse(state.isBlocked)
        assertNull(state.find(market, "C1"))
        assertEquals(2L, state.lastEngineSequence(market))
        val second = state.find(market, "C2")!!
        val restored = MatchingCommandResult.restore("C2", second.command, 1, 2, 2, second.events)
        assertNotSame(second, restored)
        assertEquals(second, restored)
        assertFailsWith<MatchingResultException> {
            MatchingCommandResult.restore("C2", second.command, 1, 2, 2, original.events)
        }
    }

    @Test
    fun `이력을 해제한 뒤 예전 등록 후보를 다시 보내도 삭제한 결과가 되살아나지 않는다`() {
        val state = prepared()
        val pending = state.prepareRegistration("C3", buy(), 3, 3, 5, buyEvents())
        state.register(pending)
        val duplicate = state.prepareRegistration("C3", buy(), 3, 3, 5, buyEvents())

        state.releaseHistory(market, "C3", OrderId("B1"))

        assertRejectedWithoutChanges(state) { state.register(pending) }
        assertRejectedWithoutChanges(state) { state.register(duplicate) }
        assertNull(state.find(market, "C3"))
        assertEquals(5L, state.lastEngineSequence(market))
    }

    @Test
    fun `결과를 지운 직후 실패하면 일부만 해제된 이력의 조회와 재사용을 차단한다`() {
        val state = prepared()
        val original = state.find(market, "C1")!!
        val pending = state.prepareRegistration("C3", buy(), 3, 3, 5, buyEvents())
        val failure = IllegalStateException("결과 삭제 직후 실패")
        val field = MatchingResultState::class.java.getDeclaredField("records").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val records = field.get(state) as MutableMap<Any, MatchingCommandResult>
        field.set(
            state,
            object : MutableMap<Any, MatchingCommandResult> by records {
                override fun remove(key: Any): MatchingCommandResult? {
                    assertSame(original, records.remove(key))
                    throw failure
                }
            },
        )

        assertSame(failure, assertFailsWith<IllegalStateException> { state.releaseHistory(market, "C1", OrderId("S1")) })
        assertTrue(state.isBlocked)
        assertFailsWith<IllegalStateException> { state.find(market, "C2") }
        assertFailsWith<IllegalStateException> { state.lastEngineSequence(market) }
        assertFailsWith<IllegalStateException> { state.snapshot() }
        assertFailsWith<IllegalStateException> { state.register(pending) }
        assertFailsWith<IllegalStateException> { state.register("C1", original.command, 1, 1, 1, original.events) }
        assertFailsWith<IllegalStateException> { state.releaseHistory(market, "C1", OrderId("S1")) }
    }
}
