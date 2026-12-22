package com.exchange.core.settlement

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CompactBalanceStorageTest {
    private val btc = AssetId("BTC")
    private val usdt = AssetId("USDT")
    private val market = MarketDefinition(MarketId("BTC-USDT"), btc, usdt, 0)
    private val buyer = UserId("B")
    private val seller = UserId("S")

    @Test
    fun `저장 표현은 원래 잔고와 목록을 붙잡지 않으며 size는 값 복원을 수행하지 않는다`() {
        val changes =
            listOf(
                BalanceChange(balance(buyer, usdt, 70_000, 30_000), balance(buyer, usdt, 71_394, 10_000)),
                BalanceChange(balance(seller, btc, 0, 2), balance(seller, btc, 0, 0)),
                BalanceChange(balance(buyer, btc, 0, 0), balance(buyer, btc, 2, 0)),
            )
        val history = CompactSettlementBalanceHistory(changes)
        var identityArrays = 0
        var numericArrays = 0
        for (field in CompactSettlementBalanceHistory::class.java.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }) {
            field.isAccessible = true
            when (val value = field.get(history)) {
                is Int -> {
                    Unit
                }

                is LongArray -> {
                    numericArrays++
                }

                is Array<*> -> {
                    identityArrays++
                    assertTrue(value.all { it is String })
                }

                else -> {
                    error("과거 잔고에 예상하지 않은 객체 보관: ${field.name}=${value?.javaClass?.name}")
                }
            }
        }
        assertEquals(1, identityArrays)
        assertEquals(1, numericArrays)
        assertEquals(changes, history)
        (field(history, "amounts") as LongArray)[0] = -1
        assertEquals(changes.size, history.size)
        assertFailsWith<IllegalArgumentException> { history[0] }
    }

    @Test
    fun `빈 변경은 그대로 재사용하고 이전 이후의 소유자 자산 금액은 각각 보존한다`() {
        val order =
            OrderAdmissionInput(market.marketId, OrderId("buy"), buyer, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(10), Quantity(1))
        val empty = OrderSettlementCandidate(order, market, emptyList(), emptyList(), emptyList())
        assertSame(empty, empty.compactForHistory())
        val original =
            OrderSettlementCandidate(
                empty.order,
                empty.market,
                emptyList(),
                listOf(BalanceChange(balance(buyer, usdt, 123, 456), balance(seller, btc, 789, 0))),
                emptyList(),
            )

        val compact = original.compactForHistory()

        assertEquals(original.balanceChanges, compact.balanceChanges)
        assertSame(original.settlements, compact.settlements)
        assertSame(original.reservationChanges, compact.reservationChanges)
        assertFailsWith<UnsupportedOperationException> { (compact.settlements as MutableList).clear() }
    }

    private fun balance(
        user: UserId,
        asset: AssetId,
        available: Long,
        held: Long,
    ): Balance = Balance(user, asset, Amount(available), Amount(held))

    private fun field(
        owner: Any,
        name: String,
    ): Any =
        owner.javaClass
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(owner)
}
