package com.exchange.core.trading

import com.exchange.core.common.OrderId
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.ClusterLineage
import java.nio.ByteBuffer
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TradingIdentifiersTest {
    @Test
    fun `업무 종류 lineage 순번과 market ordinal이 서로 구분된다`() {
        val first = ClusterLineage(0, 1)
        val second = ClusterLineage(1, 0)
        val ids =
            listOf(
                TradingIdentifiers.order(first, 1).value,
                TradingIdentifiers.order(first, 2).value,
                TradingIdentifiers.order(second, 1).value,
                TradingIdentifiers.reserve(first, 1),
                TradingIdentifiers.opening(first, 1),
                TradingIdentifiers.settlement(first, 0, 1),
                TradingIdentifiers.settlement(first, 1, 1),
                TradingIdentifiers.settlement(second, 0, 1),
            )
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { it.length <= 64 && it.all { char -> char.code in 33..126 } })
        assertEquals(TradingIdentifiers.order(first, 1), TradingIdentifiers.order(first, 1))
        assertNotEquals(TradingIdentifiers.order(ClusterLineage(-1, -1), Long.MAX_VALUE), TradingIdentifiers.order(first, 1))
    }

    @Test
    fun `ID는 고정 big endian 필드의 원문을 encode한다`() {
        assertEquals("O2AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAB", TradingIdentifiers.order(ClusterLineage(0, 0), 1).value)
        assertFailsWith<IllegalArgumentException> { TradingIdentifiers.order(ClusterLineage(0, 0), 0) }
        assertFailsWith<IllegalArgumentException> { TradingIdentifiers.settlement(ClusterLineage(0, 0), -1, 1) }
    }

    @Test
    fun `정산 ID 버퍼를 반복 사용해도 기존 big endian 형식과 반환 문자열을 유지한다`() {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val first = TradingIdentifiers.settlement(ClusterLineage(0, 0), 0, 1)
        for (lineage in listOf(ClusterLineage(0, 0), ClusterLineage(-1, -1), ClusterLineage(Long.MIN_VALUE, Long.MAX_VALUE))) {
            for (ordinal in listOf(0, 1, 255, 256, Int.MAX_VALUE)) {
                for (sequence in listOf(1L, 255L, 256L, Long.MAX_VALUE)) {
                    val bytes =
                        ByteBuffer
                            .allocate(28)
                            .putLong(lineage.high)
                            .putLong(lineage.low)
                            .putInt(ordinal)
                            .putLong(sequence)
                            .array()
                    val orderId = TradingIdentifiers.order(lineage, sequence)
                    assertEquals("S2" + encoder.encodeToString(bytes), TradingIdentifiers.settlement(lineage, ordinal, sequence))
                    assertTrue(TradingIdentifiers.matchesOrder(orderId, lineage, sequence))
                }
            }
        }
        assertEquals("S2AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQ", first)
        assertFailsWith<IllegalArgumentException> { TradingIdentifiers.settlement(ClusterLineage(0, 0), 0, 0) }
    }

    @Test
    fun `한 번 인코딩한 승인 ID 쌍은 기존 주문 예약 ID와 모든 경계값에서 동일하다`() {
        for (lineage in listOf(ClusterLineage(0, 0), ClusterLineage(1, 2), ClusterLineage(Long.MIN_VALUE, Long.MAX_VALUE))) {
            for (sequence in listOf(1L, 255L, 256L, Long.MAX_VALUE)) {
                val identifiers = TradingIdentifiers.admission(lineage, sequence)
                assertEquals(TradingIdentifiers.order(lineage, sequence), identifiers.orderId)
                assertEquals(TradingIdentifiers.reserve(lineage, sequence), identifiers.reserveTransactionId)
                assertEquals(identifiers.orderId.value.substring(2), identifiers.reserveTransactionId.substring(2))
            }
        }
        assertEquals("O2AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAB", TradingIdentifiers.admission(ClusterLineage(0, 0), 1).orderId.value)
        assertEquals("R2AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAB", TradingIdentifiers.admission(ClusterLineage(0, 0), 1).reserveTransactionId)
        assertFailsWith<IllegalArgumentException> { TradingIdentifiers.admission(ClusterLineage(0, 0), 0) }
        assertFailsWith<IllegalArgumentException> { TradingIdentifiers.admission(ClusterLineage(0, 0), -1) }
    }

    @Test
    fun `문자열 생성 없는 비교도 기존 주문 ID만 허용한다`() {
        val lineages = listOf(ClusterLineage(0, 0), ClusterLineage(-1, -1), ClusterLineage(Long.MIN_VALUE, Long.MAX_VALUE))
        for (lineage in lineages) {
            for (sequence in listOf(1L, 255L, 256L, Long.MAX_VALUE)) {
                val orderId = TradingIdentifiers.order(lineage, sequence)
                assertTrue(TradingIdentifiers.matchesOrder(orderId, lineage, sequence))
                assertFalse(TradingIdentifiers.matchesOrder(orderId, lineage, 0))
                assertFalse(TradingIdentifiers.matchesOrder(orderId, lineage, -1))
                assertFalse(TradingIdentifiers.matchesOrder(orderId, lineage, sequence xor 1L))
                assertFalse(TradingIdentifiers.matchesOrder(orderId, ClusterLineage(lineage.high xor 1L, lineage.low), sequence))
                val value = orderId.value
                for (index in value.indices) {
                    val different = if (value[index] == 'X') "x" else "X"
                    val changed = OrderId(value.replaceRange(index, index + 1, different))
                    assertFalse(TradingIdentifiers.matchesOrder(changed, lineage, sequence))
                }
                assertFalse(TradingIdentifiers.matchesOrder(OrderId("$value="), lineage, sequence))
                assertFalse(TradingIdentifiers.matchesOrder(OrderId(value.dropLast(1)), lineage, sequence))
            }
        }

        val random = Random(58)
        repeat(512) {
            val lineage = ClusterLineage(random.nextLong(), random.nextLong())
            val sequence = random.nextLong(1, Long.MAX_VALUE)
            assertTrue(TradingIdentifiers.matchesOrder(TradingIdentifiers.order(lineage, sequence), lineage, sequence))
        }
    }
}
