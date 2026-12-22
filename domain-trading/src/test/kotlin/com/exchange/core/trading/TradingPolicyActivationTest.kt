package com.exchange.core.trading

import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyMemberChange
import com.exchange.core.trading.policy.TradingPolicyChange
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class TradingPolicyActivationTest {
    @Test
    fun `회원 변경은 순서와 관계없이 같은 원문으로 봉인되며 중복이나 끝에 붙인 데이터는 거부한다`() {
        val a =
            PolicyMemberChange(
                com.exchange.core.common
                    .UserId("a"),
                0,
                "VIP",
            )
        val b =
            PolicyMemberChange(
                com.exchange.core.common
                    .UserId("b"),
                3,
                null,
            )
        val change = TradingPolicyChange("1:2", 1, "test", "", 7, 1, null, listOf(b, a))
        val bytes = PolicyCodec.encodeChange(change)
        assertContentEquals(bytes, PolicyCodec.encodeChange(change.copy(members = listOf(a, b))))
        assertFailsWith<IllegalArgumentException> { PolicyCodec.decodeChange(bytes + 0) }
        assertFailsWith<IllegalArgumentException> { PolicyCodec.encodeChange(change.copy(members = listOf(a, a))) }
    }
}
