package com.exchange.core.market

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OrderRulesTest {
    private val bands = listOf(PriceTickBand(1, 1), PriceTickBand(100, 10), PriceTickBand(500, 50))
    private val rules = OrderRules(bands, 100, 500)
    private val market =
        MarketDefinition(MarketId("B-Q"), AssetId("B"), AssetId("Q"), 1, 10, 1, entryStep = 10, rules = rules)

    @Test
    fun `구간 시작가로 금액을 맞출 수 없어도 입력 가능한 지정가를 찾는다`() {
        val onlyThree = OrderRules.initial(AssetId("Q"), 0, listOf(PriceTickBand(2, 1)), 3, 3)
        val configured = market.copy(baseAssetScale = 0, priceTick = 1, entryStep = 1, rules = onlyThree)
        assertEquals(Price(3), configured.admissibleLimitPrice())
        configured.requireInitialLimit(configured.admissibleLimitPrice(), Quantity(1))

        val middle = OrderRules.initial(AssetId("Q"), 0, listOf(PriceTickBand(3, 1), PriceTickBand(10, 10)), 35, 35)
        val restricted = configured.copy(rules = middle)
        val price = restricted.admissibleLimitPrice()
        restricted.requireInitialLimit(price, Quantity(35 / price.value))
    }

    @Test
    fun `초기 등록한 호가표와 발행한 호가표는 같은 주문을 검증하되 기존 체결 가격 허용 범위가 다르다`() {
        val initial = market.copy(rules = OrderRules.initial(market.quoteAssetId, 2, bands, 100, 500))
        assertEquals(market.priceBands(), initial.priceBands())
        initial.requireInitialLimit(Price(500), Quantity(10))
        assertFailsWith<OrderAmountOutOfRangeException> { initial.requireInitialBudget(Amount(99)) }
        assertFailsWith<IllegalArgumentException> { initial.requireExecutionUnits(Price(510), Quantity(3)) }
        market.requireExecutionUnits(Price(510), Quantity(3))
        assertFailsWith<IllegalArgumentException> { initial.copy(quoteAssetId = AssetId("X")) }
        assertFailsWith<IllegalArgumentException> { OrderRules.initial(AssetId("Q"), 0, bands, 501, 500) }
    }

    @Test
    fun `원본 구간을 보존하고 정산 가능한 첫 구간부터 신규 호가를 판정한다`() {
        val source = bands.toMutableList()
        val snapshot = OrderRules(source, 100, 500)
        source.clear()
        assertEquals(rules, snapshot)
        assertEquals(bands, snapshot.bands)
        assertFailsWith<UnsupportedOperationException> { (snapshot.bands as MutableList).clear() }
        assertEquals(10, rules.firstTick(1, 1))
        assertEquals(bands.drop(1), market.priceBands())
        assertEquals(10, market.priceTickAt(Price(499)))
        assertEquals(50, market.priceTickAt(Price(500)))
        assertFailsWith<IllegalArgumentException> { market.priceTickAt(Price(90)) }
        assertFailsWith<IllegalArgumentException> { market.copy(priceTick = 50) }
        assertFailsWith<IllegalArgumentException> { rules.firstTick(2, 1) }
    }

    @Test
    fun `접수 간격과 금액은 원주문에만 적용하고 체결에는 최저 단위의 대금 정밀도를 적용한다`() {
        market.requireInitialLimit(Price(100), Quantity(10))
        market.requireInitialLimit(Price(500), Quantity(10))
        market.requireInitialBudget(Amount(500))
        assertFailsWith<OrderAmountOutOfRangeException> { market.requireInitialBudget(Amount(99)) }
        assertFailsWith<OrderAmountOutOfRangeException> { market.requireInitialLimit(Price(500), Quantity(20)) }
        assertFailsWith<IllegalArgumentException> { market.requireInitialLimit(Price(200), Quantity(7)) }
        assertFailsWith<IllegalArgumentException> { market.requireInitialLimit(Price(510), Quantity(10)) }
        market.requireExecutionUnits(Price(510), Quantity(3))
        market.requireExecutionUnits(Price(90), Quantity(7))
        assertFailsWith<IllegalArgumentException> { market.requireExecutionUnits(Price(511), Quantity(10)) }
    }

    @Test
    fun `정렬과 배수 조건이 깨진 표와 표현할 수 없는 한도를 거절한다`() {
        for (invalid in listOf(emptyList(), bands.reversed(), bands + bands.last(), bands + PriceTickBand(600, 60))) {
            assertFailsWith<IllegalArgumentException> { OrderRules(invalid, null, null) }
        }
        for ((low, high) in listOf(null to 1L, 1L to null, 0L to 5L, 5L to 1L)) {
            assertFailsWith<IllegalArgumentException> { OrderRules(bands, low, high) }
        }
        assertFailsWith<IllegalArgumentException> { market.copy(quantityStep = 2, entryStep = 3) }
        assertFailsWith<IllegalArgumentException> { market.copy(entryStep = 0) }
        assertFailsWith<IllegalArgumentException> { market.copy(rules = OrderRules(bands, 1, 99)) }
        assertFailsWith<IllegalArgumentException> { market.copy(rules = OrderRules(bands, 101, 109)) }
        market.copy(rules = OrderRules(bands, 110, 110)).requireInitialLimit(Price(110), Quantity(10))
    }

    @Test
    fun `한도 검산 예산을 넘으면 주문 불가능과 구별하고 뒤 구간의 가능한 주문도 확인한다`() {
        val fixed = market.copy(baseAssetScale = 0, priceTick = 1, entryStep = 1, rules = OrderRules.fixed(1))
        val amount = 10_007L * 20_011L
        val narrow = listOf(PriceTickBand(2, 1), PriceTickBand(50_000, 50_000))
        fixed.requireInitialLimit(Price(10_007), Quantity(20_011))
        assertFailsWith<OrderValidationBudgetExceededException> { fixed.copy(rules = OrderRules(narrow, amount, amount)) }
        val impossible = assertFailsWith<IllegalArgumentException> { fixed.copy(rules = OrderRules(narrow, 50_021, 50_021)) }
        assertEquals("no representable order within amount limits", impossible.message)
        val later = listOf(PriceTickBand(2, 1), PriceTickBand(50_000, 1))
        fixed.copy(rules = OrderRules(later, amount, amount)).requireInitialLimit(Price(amount), Quantity(1))
    }

    @Test
    fun `한도 하나의 검산 예산은 모든 호가 구간이 공유하고 각 구간의 경계를 먼저 검사한다`() {
        val fixed = market.copy(baseAssetScale = 0, priceTick = 1, entryStep = 1, rules = OrderRules.fixed(1))
        val amount = 10_007L * 20_011L

        fun segmented(boundary: Long): OrderRules {
            val table = listOf(PriceTickBand(2, 1), PriceTickBand(boundary, 1), PriceTickBand(50_000, 50_000))
            return OrderRules(table, amount, amount)
        }
        assertFailsWith<OrderValidationBudgetExceededException> { fixed.copy(rules = segmented(6_000)) }
        for (edge in listOf(10_007L, 10_008L)) {
            fixed.copy(rules = segmented(edge)).requireInitialLimit(Price(10_007), Quantity(20_011))
        }
        val many = List(32) { PriceTickBand(2L + it * 20_000, 1) }
        val large = 1_000_000_007L * 1_000_000_009L
        fixed.copy(rules = OrderRules(many, large, large)).requireInitialLimit(Price(large), Quantity(1))
    }

    @Test
    fun `작은 호가표의 금액 한도는 모든 정수 주문을 열거한 결과와 같다`() {
        val table = listOf(PriceTickBand(3, 1), PriceTickBand(12, 4), PriceTickBand(64, 16))
        val fixed = market.copy(baseAssetScale = 0, priceTick = 1, entryStep = 2, rules = OrderRules.fixed(1))
        val amounts =
            buildSet {
                for (price in 3L..180) {
                    val tick = table.last { it.fromInclusive <= price }.tick
                    if (price % tick != 0L) continue
                    for (quantity in 2L..180 step 2) add(price * quantity)
                }
            }
        for (minimum in 1L..160) {
            for (maximum in listOf(minimum, minimum + 1, minimum + 10)) {
                val expected = (minimum..maximum).any { it in amounts }
                val initial = OrderRules.initial(fixed.quoteAssetId, 0, table, minimum, maximum)
                val published = OrderRules(table, minimum, maximum)
                for (rule in listOf(initial, published)) {
                    if (!expected) {
                        assertFailsWith<IllegalArgumentException>("min=$minimum, max=$maximum") { fixed.copy(rules = rule) }
                        continue
                    }
                    val configured = fixed.copy(rules = rule)
                    val price = configured.admissibleLimitPrice()
                    val steps = Math.ceilDiv(minimum, price.value * configured.entryStep)
                    configured.requireInitialLimit(price, Quantity(steps * configured.entryStep))
                }
            }
        }
    }

    @Test
    fun `호가와 최소 체결 단위의 곱이 Long 경계를 넘나들어도 정밀도를 정확하게 판정한다`() {
        val units = listOf(1L, 2L, 5L, 10L, 100_000_000L, 1_000_000_000_000_000_000L, Long.MAX_VALUE - 1, Long.MAX_VALUE)
        for (scale in 0..18) {
            val base = BaseAssetScale.fromDecimalPlaces(scale)
            val divisor = BigInteger.TEN.pow(scale)
            for (tick in units) {
                for (step in units) {
                    val product = BigInteger.valueOf(tick) * BigInteger.valueOf(step)
                    assertEquals(product.mod(divisor) == BigInteger.ZERO, base.canRepresentQuote(tick, step))
                }
            }
        }
    }

    @Test
    fun `무제한이어도 최종 대금과 수량이 Long 범위여야 한다`() {
        val max = Long.MAX_VALUE
        val unlimited = OrderRules(listOf(PriceTickBand(10, 10)), null, null)
        val one = market.copy(rules = unlimited, entryStep = 1)
        one.requireInitialLimit(Price(10), Quantity(max))
        assertFailsWith<OrderAmountOutOfRangeException> { one.requireInitialLimit(Price(20), Quantity(max)) }
        assertFailsWith<IllegalArgumentException> { one.copy(baseAssetScale = 0, entryStep = max) }
    }
}
