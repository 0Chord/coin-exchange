package com.exchange.core.matching.result

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.order.Side
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame

class MatchingResultCheckpointTest : MatchingResultTestFixture() {
    @Test
    fun `활성 결과는 입력 순서로 복원하고 빈 구간과 결과 없는 마켓의 최대 순번도 유지한다`() {
        val state = MatchingResultState()
        val emptyMarket = MarketId("ETH-USDT")
        val first = resting("C1", "S1", 1)
        val other = resting("C1", "S1", 1, otherMarket)
        val later = resting("C3", "S3", 3)
        val results = mutableListOf(later, other, first)
        val sequences = linkedMapOf(market to 5L, otherMarket to 1L, emptyMarket to 10L)

        state.restoreActiveCheckpoint(sequences, results)
        results.clear()
        sequences.clear()

        assertEquals(listOf(later, other, first), state.snapshot().results)
        assertEquals(10L, state.lastEngineSequence(emptyMarket))
        assertSame(first, state.find(market, "C1"))
        assertSame(other, state.find(otherMarket, "C1"))
        assertSame(first, state.register("C1", first.command, 1, 1, 1, first.events))
        val duplicate = resting("new-id", "S1", 6)
        assertRejectedWithoutChanges(state, MatchingResultException.Reason.DUPLICATE_SUBMIT) {
            state.register(duplicate.commandId, duplicate.command, 1, 6, 6, duplicate.events)
        }
        val next = resting("C6", "S6", 6)
        assertEquals(next, state.register(next.commandId, next.command, 1, 6, 6, next.events))
    }

    @Test
    fun `뒤쪽 마켓의 순번 범위가 겹치면 아무것도 반영하지 않고 올바른 체크포인트로 재시도할 수 있다`() {
        val state = MatchingResultState()
        val other = resting("C1", "S1", 1, otherMarket)
        val multiple = MatchingCommandResult.restore("C3", buy(), 3, 3, 5, buyEvents())
        val sequences = mapOf(otherMarket to 1L, market to 6L)

        assertFailsWith<IllegalArgumentException> {
            state.restoreActiveCheckpoint(sequences, listOf(other, resting("C4", "S4", 4), multiple))
        }

        assertFalse(state.isBlocked)
        assertEquals(emptyList(), state.snapshot().results)
        assertEquals(emptyMap(), state.snapshot().lastEngineSequences)
        val valid = listOf(other, resting("C6", "S6", 6), multiple)
        state.restoreActiveCheckpoint(sequences, valid)
        assertEquals(valid, state.snapshot().results)
    }

    @Test
    fun `중복 명령과 중복 주문 및 취소 결과를 거절하고 이전 준비를 유지한다`() {
        val first = resting("C1", "S1", 1)
        val cancel = CancelOrderCommand(market, OrderId("S1"), UserId("U-S1"))
        val cancelled = OrderCancelled(market, 2, cancel.orderId, cancel.userId, Quantity(1))
        val invalid =
            listOf(
                resting("C1", "S2", 2),
                resting("C2", "S1", 2),
                MatchingCommandResult.restore("cancel", cancel, 1, 2, 2, listOf(cancelled)),
            )
        for (second in invalid) {
            val state = MatchingResultState()
            val prepared = state.prepareRegistration("C1", first.command, 1, 1, 1, first.events)
            assertFailsWith<IllegalArgumentException> {
                state.restoreActiveCheckpoint(mapOf(market to 2L), listOf(first, second))
            }
            assertEquals(first, state.register(prepared))
        }
    }

    @Test
    fun `복원으로 마켓 순번이 바뀌지 않아도 복원 전에 준비한 결과는 등록할 수 없다`() {
        val state = MatchingResultState()
        val first = resting("C1", "S1", 1)
        val old = state.prepareRegistration("C1", first.command, 1, 1, 1, first.events)

        state.restoreActiveCheckpoint(mapOf(otherMarket to 2L), emptyList())

        assertFailsWith<IllegalArgumentException> { state.register(old) }
        assertEquals(emptyList(), state.snapshot().results)
        val fresh = state.prepareRegistration("C1", first.command, 1, 1, 1, first.events)
        assertEquals(first, state.register(fresh))
    }

    @Test
    fun `순번이 없거나 양수가 아니거나 결과 범위보다 작으면 복원하지 않는다`() {
        val state = MatchingResultState()
        val before = state.snapshot()
        val result = resting("C2", "S2", 2)
        for (sequences in listOf(emptyMap(), mapOf(market to 1L), mapOf(market to 2L, otherMarket to 0L))) {
            assertFailsWith<IllegalArgumentException> { state.restoreActiveCheckpoint(sequences, listOf(result)) }
            assertEquals(before, state.snapshot())
        }
    }

    private fun resting(
        id: String,
        order: String,
        sequence: Long,
        marketId: MarketId = market,
    ): MatchingCommandResult {
        val command = submit(order, "U-$order", Side.SELL, 90, 1).copy(marketId = marketId)
        val event = entered(sequence, order, "U-$order", Side.SELL, 90, 1).copy(marketId = marketId)
        return MatchingCommandResult.restore(id, command, 1, sequence, sequence, listOf(event))
    }
}
