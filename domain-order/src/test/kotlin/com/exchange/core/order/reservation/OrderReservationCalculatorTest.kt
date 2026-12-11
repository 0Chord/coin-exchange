package com.exchange.core.order.reservation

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
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OrderReservationCalculatorTest {
    private val calculator = OrderReservationCalculator(TradingFeeReserveCalculator())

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
    fun `지정가 매수의 수수료 예약액은 전달한 수수료 정책으로 계산한다`() {
        val market = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), AssetId("KRW"), 0)
        val newPolicy =
            feePolicySnapshot.copy(
                scheduleVersion = 2,
                feeRates = MakerTakerFeeRates(FeeRate(20_000), FeeRate(30_000)),
            )

        val originalRequirement = calculator.calculate(market, Side.BUY, Price(100), Quantity(5), feePolicySnapshot)
        val updatedRequirement = calculator.calculate(market, Side.BUY, Price(100), Quantity(5), newPolicy)

        assertEquals(Amount(5), originalRequirement.feeReserveAmount)
        assertEquals(Amount(15), updatedRequirement.feeReserveAmount)
    }

    @Test
    fun `지정가 주문에는 시장가 매수 예산을 함께 전달할 수 없다`() {
        val market = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), AssetId("KRW"), 0)
        val error =
            assertFailsWith<IllegalArgumentException> {
                calculator.calculate(market, Side.BUY, Price(100), Quantity(5), feePolicySnapshot, quoteBudget = Amount(500))
            }

        assertEquals("LIMIT orders cannot carry a quote budget", error.message)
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
    fun `지정가 매수는 최소 단위 미만 수수료 예약액을 올림한다`() {
        val market = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), AssetId("KRW"), 0)
        val policy = feePolicySnapshot.copy(feeRates = MakerTakerFeeRates(FeeRate(500), FeeRate(1_000)))

        val requirement = calculator.calculate(market, Side.BUY, Price(1_001), Quantity(1), policy)

        assertEquals(Amount(2), requirement.feeReserveAmount)
        assertEquals(Amount(1_003), requirement.totalReserveAmount)
    }

    @Test
    fun `무료 수수료 정책의 지정가 매수는 거래 대금만 예약한다`() {
        val market = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), AssetId("KRW"), 0)
        val policy = feePolicySnapshot.copy(feeRates = MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO))

        val requirement = calculator.calculate(market, Side.BUY, Price(100), Quantity(1), policy)

        assertEquals(Amount.ZERO, requirement.feeReserveAmount)
        assertEquals(Amount(100), requirement.totalReserveAmount)
    }

    @Test
    fun `현물 지정가 매수는 선물 수수료 정책을 거부한다`() {
        val market = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), AssetId("KRW"), 0)
        val policy = feePolicySnapshot.copy(productType = FeeProductType.PERPETUAL_FUTURES)

        val error =
            assertFailsWith<IllegalArgumentException> {
                calculator.calculate(market, Side.BUY, Price(100), Quantity(1), policy)
            }

        assertEquals("BUY order funding requires a SPOT fee policy", error.message)
    }

    @Test
    fun `지정가 매수의 거래 대금과 수수료 합계가 Long 범위를 넘으면 거부한다`() {
        val market = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), AssetId("KRW"), 0)

        val error =
            assertFailsWith<IllegalArgumentException> {
                calculator.calculate(market, Side.BUY, Price(Long.MAX_VALUE), Quantity(1), feePolicySnapshot)
            }

        assertEquals("BUY total required amount overflow", error.message)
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
