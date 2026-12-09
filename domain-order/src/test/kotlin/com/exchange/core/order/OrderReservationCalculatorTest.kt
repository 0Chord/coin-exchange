package com.exchange.core.order

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.order.market.MarketDefinition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class OrderReservationCalculatorTest {
    private val calculator =
        OrderReservationCalculator(
            buyOrderFundingQuoteCalculator =
                BuyOrderFundingQuoteCalculator(
                    feeReserveCalculator = TradingFeeReserveCalculator(),
                ),
        )

    private val feePolicySnapshot =
        TradingFeePolicySnapshot(
            productType = FeeProductType.SPOT,
            feeTier = FeeTier.NORMAL,
            scheduleVersion = 1,
            feeRates =
                MakerTakerFeeRates(
                    makerFeeRate = FeeRate(5_000),
                    takerFeeRate = FeeRate(10_000),
                ),
        )

    @Test
    fun `같은 지정가 요구액은 매수와 매도 각각 최근 계산을 재사용한다`() {
        val quoteCalculator = BuyOrderFundingQuoteCalculator(TradingFeeReserveCalculator())
        val baseline = OrderReservationCalculator(quoteCalculator, fixtureReuseLimitRequirements = false)
        val candidate = OrderReservationCalculator(quoteCalculator, fixtureReuseLimitRequirements = true)
        val market = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), AssetId("KRW"), 0)
        val buy = candidate.calculate(market, Side.BUY, Price(100), Quantity(5), feePolicySnapshot)
        val sell = candidate.calculate(market, Side.SELL, Price(100), Quantity(25), feePolicySnapshot)
        assertEquals(baseline.calculate(market, Side.BUY, Price(100), Quantity(5), feePolicySnapshot), buy)
        assertEquals(baseline.calculate(market, Side.SELL, Price(100), Quantity(25), feePolicySnapshot), sell)
        assertSame(buy, candidate.calculate(market.copy(), Side.BUY, Price(100), Quantity(5), feePolicySnapshot.copy()))
        assertSame(sell, candidate.calculate(market, Side.SELL, Price(100), Quantity(25), feePolicySnapshot))

        val newPolicy =
            feePolicySnapshot.copy(
                scheduleVersion = 2,
                feeRates = MakerTakerFeeRates(FeeRate(20_000), FeeRate(30_000)),
            )
        val newMarket = market.copy(quoteAssetId = AssetId("USDT"))
        val changed =
            listOf(
                candidate.calculate(market, Side.BUY, Price(110), Quantity(5), feePolicySnapshot),
                candidate.calculate(market, Side.BUY, Price(100), Quantity(10), feePolicySnapshot),
                candidate.calculate(market, Side.BUY, Price(100), Quantity(5), newPolicy),
                candidate.calculate(newMarket, Side.BUY, Price(100), Quantity(5), newPolicy),
            )
        assertEquals(
            listOf(
                baseline.calculate(market, Side.BUY, Price(110), Quantity(5), feePolicySnapshot),
                baseline.calculate(market, Side.BUY, Price(100), Quantity(10), feePolicySnapshot),
                baseline.calculate(market, Side.BUY, Price(100), Quantity(5), newPolicy),
                baseline.calculate(newMarket, Side.BUY, Price(100), Quantity(5), newPolicy),
            ),
            changed,
        )
        assertNotSame(buy, candidate.calculate(market, Side.BUY, Price(100), Quantity(5), feePolicySnapshot))
        assertSame(sell, candidate.calculate(market, Side.SELL, Price(100), Quantity(25), feePolicySnapshot))
    }

    @Test
    fun `조회한 적 있는 값으로도 다른 호가 단위와 시장가 입력을 제한한다`() {
        val cache = OrderReservationCalculator(BuyOrderFundingQuoteCalculator(TradingFeeReserveCalculator()), true)
        val market = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), AssetId("KRW"), 0, marketOrderProtectionBps = 100)
        val valid = cache.calculate(market, Side.BUY, Price(100), Quantity(5), feePolicySnapshot)
        assertFailsWith<IllegalArgumentException> {
            cache.calculate(market.copy(priceTick = 3), Side.BUY, Price(100), Quantity(5), feePolicySnapshot)
        }
        assertFailsWith<IllegalArgumentException> {
            cache.calculate(market.copy(quantityStep = 2), Side.BUY, Price(100), Quantity(5), feePolicySnapshot)
        }
        assertFailsWith<IllegalArgumentException> {
            cache.calculate(market, Side.BUY, Price(100), Quantity(0), feePolicySnapshot)
        }
        assertFailsWith<IllegalArgumentException> {
            cache.calculate(market, Side.BUY, Price(100), Quantity(Long.MAX_VALUE), feePolicySnapshot)
        }
        assertFailsWith<IllegalArgumentException> {
            cache.calculate(market, Side.BUY, Price(100), Quantity(5), feePolicySnapshot, quoteBudget = Amount(500))
        }
        val marketOrder = cache.calculate(market, Side.BUY, null, null, feePolicySnapshot, OrderType.MARKET, Amount(500))
        assertEquals(
            calculator.calculate(market, Side.BUY, null, null, feePolicySnapshot, OrderType.MARKET, Amount(500)),
            marketOrder,
        )
        assertNotSame(marketOrder, cache.calculate(market, Side.BUY, null, null, feePolicySnapshot, OrderType.MARKET, Amount(500)))
        assertSame(valid, cache.calculate(market, Side.BUY, Price(100), Quantity(5), feePolicySnapshot))
    }

    @Test
    fun `BUY 주문은 quote asset의 거래 대금과 최대 수수료를 예약한다`() {
        val market =
            MarketDefinition(
                marketId = MarketId("BTC-KRW"),
                baseAssetId = AssetId("BTC"),
                quoteAssetId = AssetId("KRW"),
                baseAssetScale = 0,
            )

        val requirement =
            calculator.calculate(
                market = market,
                side = Side.BUY,
                price = Price(100),
                quantity = Quantity(5),
                feePolicySnapshot = feePolicySnapshot,
            )

        assertEquals(
            ReservationRequirement(
                assetId = AssetId("KRW"),
                tradeReserveAmount = Amount(500),
                feeReserveAmount = Amount(5),
            ),
            requirement,
        )
    }

    @Test
    fun `SELL 주문은 base asset을 동결한다`() {
        val market =
            MarketDefinition(
                marketId = MarketId("BTC-KRW"),
                baseAssetId = AssetId("BTC"),
                quoteAssetId = AssetId("KRW"),
                baseAssetScale = 0,
            )

        val requirement =
            calculator.calculate(
                market = market,
                side = Side.SELL,
                price = Price(100),
                quantity = Quantity(5),
                feePolicySnapshot = feePolicySnapshot,
            )

        assertEquals(
            ReservationRequirement(
                assetId = AssetId("BTC"),
                tradeReserveAmount = Amount(5),
                feeReserveAmount = Amount.ZERO,
            ),
            requirement,
        )
    }

    @Test
    fun `BUY 동결 금액은 base asset scale을 적용한다`() {
        val market =
            MarketDefinition(
                marketId = MarketId("BTC-KRW"),
                baseAssetId = AssetId("BTC"),
                quoteAssetId = AssetId("KRW"),
                baseAssetScale = 8,
                priceTick = 2,
                quantityStep = 50_000_000,
            )

        val requirement =
            calculator.calculate(
                market = market,
                side = Side.BUY,
                price = Price(100_000_000),
                quantity = Quantity(50_000_000),
                feePolicySnapshot = feePolicySnapshot,
            )

        assertEquals(
            ReservationRequirement(
                assetId = AssetId("KRW"),
                tradeReserveAmount = Amount(50_000_000),
                feeReserveAmount = Amount(500_000),
            ),
            requirement,
        )
    }

    @Test
    fun `BUY 주문 수량이 마켓 단위와 맞지 않으면 거부한다`() {
        val market =
            MarketDefinition(
                marketId = MarketId("BTC-KRW"),
                baseAssetId = AssetId("BTC"),
                quoteAssetId = AssetId("KRW"),
                baseAssetScale = 8,
            )

        val error =
            assertFailsWith<IllegalArgumentException> {
                calculator.calculate(
                    market = market,
                    side = Side.BUY,
                    price = Price(1),
                    quantity = Quantity(1),
                    feePolicySnapshot = feePolicySnapshot,
                )
            }

        assertEquals(
            "order quantity must align with market quantity step",
            error.message,
        )
    }

    @Test
    fun `BUY SELL 전체 quote 대금이 Long 범위를 넘으면 예약 전에 거부한다`() {
        val market =
            MarketDefinition(
                marketId = MarketId("BTC-KRW"),
                baseAssetId = AssetId("BTC"),
                quoteAssetId = AssetId("KRW"),
                baseAssetScale = 0,
            )

        Side.entries.forEach { side ->
            val error =
                assertFailsWith<IllegalArgumentException> {
                    calculator.calculate(
                        market = market,
                        side = side,
                        price = Price(Long.MAX_VALUE),
                        quantity = Quantity(2),
                        feePolicySnapshot = feePolicySnapshot,
                    )
                }

            assertEquals("reservation amount overflow", error.message)
        }
    }

    @Test
    fun `시장가 BUY는 구매대금과 수수료를 합한 입력 예산만 예약한다`() {
        val market = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), AssetId("KRW"), 0, marketOrderProtectionBps = 1_000)
        val requirement =
            calculator.calculate(
                market = market,
                side = Side.BUY,
                price = null,
                quantity = null,
                feePolicySnapshot = feePolicySnapshot,
                orderType = OrderType.MARKET,
                quoteBudget = Amount(300),
            )

        assertEquals(Amount(300), requirement.totalReserveAmount)
        assertEquals(Amount(300), requirement.tradeReserveAmount)
        assertEquals(Amount.ZERO, requirement.feeReserveAmount)
        assertEquals(market.quoteAssetId, requirement.assetId)
    }

    @Test
    fun `시장가 SELL은 가격 없이 수량 단위를 검사하고 코인만 예약한다`() {
        val market =
            MarketDefinition(
                MarketId("BTC-KRW"),
                AssetId("BTC"),
                AssetId("KRW"),
                1,
                priceTick = 10,
                quantityStep = 2,
                marketOrderProtectionBps = 1_000,
            )
        val requirement =
            calculator.calculate(market, Side.SELL, null, Quantity(4), feePolicySnapshot, OrderType.MARKET)

        assertEquals(ReservationRequirement(market.baseAssetId, Amount(4), Amount.ZERO), requirement)
        assertFailsWith<IllegalArgumentException> {
            calculator.calculate(market, Side.SELL, null, Quantity(3), feePolicySnapshot, OrderType.MARKET)
        }
    }

    @Test
    fun `시장가 예약은 비활성 설정과 서로 충돌하는 입력을 거절한다`() {
        val market = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), AssetId("KRW"), 0)
        assertFailsWith<IllegalArgumentException> {
            calculator.calculate(market, Side.BUY, null, null, feePolicySnapshot, OrderType.MARKET, Amount(100))
        }
        val enabledMarket = market.copy(marketOrderProtectionBps = 1_000)
        assertFailsWith<IllegalArgumentException> {
            calculator.calculate(enabledMarket, Side.BUY, Price(100), null, feePolicySnapshot, OrderType.MARKET, Amount(100))
        }
        assertFailsWith<IllegalArgumentException> {
            calculator.calculate(enabledMarket, Side.BUY, null, Quantity(1), feePolicySnapshot, OrderType.MARKET, Amount(100))
        }
        assertFailsWith<IllegalArgumentException> {
            calculator.calculate(enabledMarket, Side.BUY, null, null, feePolicySnapshot, OrderType.MARKET, Amount.ZERO)
        }
        assertFailsWith<IllegalArgumentException> {
            calculator.calculate(enabledMarket, Side.SELL, null, Quantity(1), feePolicySnapshot, OrderType.MARKET, Amount(100))
        }
    }
}
