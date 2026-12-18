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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KrwOrderPolicyTest {
    private val policy = OrderPolicy.KRW_V1
    private val krw = AssetId("KRW")
    private val btc = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), krw, 8, 100_000_000, 1, 500, policy)
    private val pepe = MarketDefinition(MarketId("PEPE-KRW"), AssetId("PEPE"), krw, 0, 1, 1, 500, policy)
    private val min = 500_000_000_000L
    private val max = 100_000_000_000_000_000L

    @Test
    fun `발행 초기값에는 체결 정밀도로 걸러내기 전의 불변 전체 구간을 보존한다`() {
        val full = policy.rawBands()
        assertEquals(pepe.priceBands(), full)
        assertEquals(btc.priceBands(), full.drop(8))
        assertFailsWith<UnsupportedOperationException> { (full as MutableList).clear() }
        val restored = btc.copy(orderPolicy = null, rules = OrderRules(full, min, max))
        assertEquals(btc.priceBands(), restored.priceBands())
        assertEquals(full, restored.rules?.bands)
    }

    @Test
    fun `모든 원화 호가 경계에서는 새 가격 구간이 적용되고 바로 아래는 직전 간격이다`() {
        val table =
            listOf(
                "0.00000001" to "0.00000001",
                "0.00001" to "0.0000001",
                "0.0001" to "0.000001",
                "0.001" to "0.00001",
                "0.01" to "0.0001",
                "0.1" to "0.001",
                "1" to "0.01",
                "10" to "0.1",
                "100" to "1",
                "1000" to "1",
                "5000" to "5",
                "10000" to "10",
                "50000" to "50",
                "100000" to "100",
                "500000" to "500",
                "1000000" to "1000",
                "2000000" to "1000",
            )
        var previous = 1L
        for ((from, step) in table) {
            val lower = atoms(from)
            val tick = atoms(step)
            assertEquals(tick, pepe.priceTickAt(Price(lower)))
            if (lower > 1) {
                assertEquals(previous, pepe.priceTickAt(Price(lower - 1)))
                pepe.requireOrderUnits(Price(lower - previous), Quantity(1))
            }
            pepe.requireOrderUnits(Price(lower), Quantity(1))
            pepe.requireOrderUnits(Price(lower + tick), Quantity(1))
            if (tick > 1) assertFailsWith<IllegalArgumentException> { pepe.requireOrderUnits(Price(lower + 1), Quantity(1)) }
            previous = tick
        }
    }

    @Test
    fun `주문가로 호가를 결정하고 1사토시 대금이 정확한 구간부터 노출한다`() {
        assertEquals(PriceTickBand(atoms("100"), atoms("1")), btc.priceBands().first())
        assertEquals(PriceTickBand(1, 1), pepe.priceBands().first())
        assertFailsWith<IllegalArgumentException> { btc.requireOrderUnits(Price(atoms("99.9")), Quantity(10)) }
        btc.requireOrderUnits(Price(atoms("100")), Quantity(1))
        for (market in listOf(btc, pepe)) {
            market.requireOrderUnits(Price(atoms("4999")), Quantity(1))
            market.requireOrderUnits(Price(atoms("5000")), Quantity.ZERO)
            assertFailsWith<IllegalArgumentException> { market.requireOrderUnits(Price(atoms("5001")), Quantity(1)) }
            market.requireOrderUnits(Price(atoms("5005")), Quantity(1))
            assertFailsWith<UnsupportedOperationException> { (market.priceBands() as MutableList).clear() }
        }
        val fixed = btc.copy(orderPolicy = null)
        assertTrue(fixed.priceBands().isEmpty())
        fixed.requireInitialLimit(Price(atoms("5001")), Quantity(1))
        fixed.requireInitialBudget(Amount(1))
    }

    @Test
    fun `총액 양 끝은 허용하고 잔량에는 한도를 적용하지 않는다`() {
        val price = Price(atoms("100000000"))
        btc.requireInitialLimit(price, Quantity(5_000))
        btc.requireInitialLimit(price, Quantity(1_000_000_000))
        btc.requireOrderUnits(price, Quantity(1))
        assertEquals(Amount(atoms("1")), btc.quoteAmount(price, Quantity(1)))
        assertFailsWith<OrderAmountOutOfRangeException> { btc.requireInitialLimit(price, Quantity(4_999)) }
        assertFailsWith<OrderAmountOutOfRangeException> { btc.requireInitialLimit(price, Quantity(1_000_000_001)) }
        for (amount in listOf(min, max)) {
            pepe.requireInitialLimit(Price(1), Quantity(amount))
            btc.requireInitialBudget(Amount(amount))
        }
        for (amount in listOf(min - 1, max + 1, Long.MAX_VALUE)) {
            assertFailsWith<OrderAmountOutOfRangeException> { pepe.requireInitialLimit(Price(1), Quantity(amount)) }
            assertFailsWith<OrderAmountOutOfRangeException> { btc.requireInitialBudget(Amount(amount)) }
        }
    }

    @Test
    fun `PEPE는 한 개 간격으로 최소 이상 최대 이하를 계산한다`() {
        val price = Price(6_000)
        assertEquals(10L, pepe.priceTickAt(price))
        pepe.requireInitialLimit(price, Quantity(83_333_334))
        pepe.requireInitialLimit(price, Quantity(16_666_666_666_666))
        assertEquals(Amount(min + 4_000), pepe.quoteAmount(price, Quantity(83_333_334)))
        assertFailsWith<OrderAmountOutOfRangeException> { pepe.requireInitialLimit(price, Quantity(83_333_333)) }
        assertFailsWith<OrderAmountOutOfRangeException> { pepe.requireInitialLimit(price, Quantity(16_666_666_666_667)) }
        assertFalse(pepe.acceptsOrderAmount(price, Quantity(Long.MAX_VALUE)))
        assertFalse(btc.acceptsOrderAmount(Price(atoms("100000000")), Quantity(Long.MAX_VALUE)))
    }

    @Test
    fun `주문 대금에 최소 단위 미만이 남으면 중간 곱의 크기와 무관하게 한도 검사를 거절한다`() {
        val market = btc.copy(quantityStep = 100, priceTick = 1_000_000)
        val price = Price(atoms("1.01"))
        for (quantity in listOf(Quantity(1), Quantity(500_000_000_001))) {
            val error = assertFailsWith<IllegalArgumentException> { market.quoteAmount(price, quantity) }
            val rangeError = assertFailsWith<IllegalArgumentException> { market.acceptsOrderAmount(price, quantity) }
            assertEquals(error.message, rangeError.message)
        }
        assertTrue(market.acceptsOrderAmount(price, Quantity(500_000_000_000)))
        assertFalse(market.acceptsOrderAmount(price, Quantity(9_200_000_000_000_000_000)))
    }

    @Test
    fun `모든 호가 구간에서 분할 대금은 정확하며 중간 곱이 커도 한도를 판정한다`() {
        val fractional = btc.copy(quantityStep = 100, priceTick = 1_000_000)
        for (market in listOf(pepe, btc, fractional)) {
            val divisor = BigInteger.TEN.pow(market.baseAssetScale)
            for (band in market.priceBands()) {
                val price = Price(band.fromInclusive + band.tick)
                val step = market.quantityStep
                val perStep = price.value.toBigInteger() * step.toBigInteger() / divisor
                val lots = max.toBigInteger() / perStep
                val quantity = Quantity(lots.longValueExact() * step)
                val total = market.quoteAmount(price, quantity)
                assertEquals(price.value.toBigInteger() * quantity.value.toBigInteger(), total.value.toBigInteger() * divisor)
                assertEquals(
                    total.value,
                    market.quoteAmount(price, Quantity(step)).value + market.quoteAmount(price, Quantity(quantity.value - step)).value,
                )
                assertTrue(market.acceptsOrderAmount(price, quantity))
                assertFalse(market.acceptsOrderAmount(price, Quantity(quantity.value + step)))
            }
        }
    }

    @Test
    fun `정책 코드와 원화 자릿수 및 최저 호가가 어긋나면 설정을 거부한다`() {
        assertEquals(policy, OrderPolicy.fromCode(1))
        assertFailsWith<IllegalArgumentException> { OrderPolicy.fromCode(0) }
        assertFailsWith<IllegalArgumentException> { OrderPolicy.fromCode(2) }
        assertFailsWith<IllegalArgumentException> { btc.copy(quoteAssetId = AssetId("USDT")) }
        assertFailsWith<IllegalArgumentException> { pepe.copy(priceTick = 10) }
        assertFailsWith<IllegalArgumentException> { btc.copy(baseAssetScale = 18) }
        assertFailsWith<IllegalArgumentException> { pepe.copy(quantityStep = Long.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { pepe.copy(quantityStep = max + 1L) }
        pepe.copy(quantityStep = max).requireInitialLimit(Price(1), Quantity(max))

        fun listed(scale: Int?) =
            object : ListedMarket {
                override val market = btc
                override val quoteAssetScale = scale
            }
        MarketCatalog(listOf(listed(8)))
        assertFailsWith<IllegalArgumentException> { MarketCatalog(listOf(listed(0))) }
        assertFailsWith<IllegalArgumentException> { MarketCatalog(listOf(listed(null))) }
    }

    @Test
    fun `같은 원화를 쓰는 고정 호가 마켓도 기존 자릿수를 명시해야 한다`() {
        fun listed(
            definition: MarketDefinition,
            scale: Int?,
        ) = object : ListedMarket {
            override val market = definition
            override val quoteAssetScale = scale
        }
        val fixed = pepe.copy(orderPolicy = null)
        val policyMarket = listed(btc, 8)
        MarketCatalog(listOf(listed(fixed, null)))
        MarketCatalog(listOf(listed(fixed, 8), policyMarket))
        for (scale in listOf(null, 0)) {
            assertFailsWith<IllegalArgumentException> { MarketCatalog(listOf(listed(fixed, scale), policyMarket)) }
            assertFailsWith<IllegalArgumentException> { MarketCatalog(listOf(policyMarket, listed(fixed, scale))) }
        }
    }

    private fun atoms(krw: String) = krw.toBigDecimal().movePointRight(8).longValueExact()
}
