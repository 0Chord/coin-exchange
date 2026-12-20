package com.exchange.core.fee

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FeeTierTest {
    @Test
    fun `동적 코드는 값으로 비교하고 기존 포맷은 고정 등급만 복원한다`() {
        val tier = FeeTier.of("VIP_4")
        assertEquals(tier, FeeTier.of("VIP_4"))
        assertEquals("VIP_4", tier.toString())
        assertFailsWith<IllegalArgumentException> { FeeTier.valueOf(tier.name) }
        FeeTier.entries.forEach {
            assertEquals(it, FeeTier.valueOf(it.name))
            assertEquals(it, FeeTier.of(it.name))
        }
        for (invalid in listOf("", "vip", "1VIP", " VIP", "VIP\n", "V".repeat(65))) {
            assertFailsWith<IllegalArgumentException> { FeeTier.of(invalid) }
        }
    }
}
