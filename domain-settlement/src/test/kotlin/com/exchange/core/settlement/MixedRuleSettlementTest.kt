package com.exchange.core.settlement

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeeCalculator
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.TradingOrderKey
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MixedRuleSettlementTest {
    private val market = MarketId("B-Q")
    private val p7 = MarketDefinition(market, AssetId("B"), AssetId("Q"), 0, rules = OrderRules(listOf(PriceTickBand(1, 1)), 1, 10_000))
    private val p8 = p7.copy(priceTick = 10, entryStep = 4, rules = OrderRules(listOf(PriceTickBand(10, 10)), 3_000, 10_000))
    private val fees = TradingFeeReserveCalculator()
    private val reserve = OrderReservationCalculator(fees)
    private val fill = OrderFillSettlementCalculator(TradingFeeCalculator(), fees)
    private val settlement = OrderSettlementCalculator(fill, reserve, fees, SettlementLedgerTransactions())
    private val oldRates = TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 7, MakerTakerFeeRates(FeeRate(300), FeeRate(500)))
    private val newRates =
        oldRates.copy(
            feeTier = FeeTier.of("VIP_4"),
            scheduleVersion = 8,
            feeRates = MakerTakerFeeRates(FeeRate.ZERO, FeeRate(800)),
        )
    private val sell = reserve.open(p8, OrderId("sell"), UserId("B"), Side.SELL, Price(1_000), Quantity(4), newRates)
    private val order =
        OrderAdmissionInput(
            market,
            sell.orderId,
            sell.userId,
            sell.side,
            OrderType.LIMIT,
            TimeInForce.GTC,
            sell.limitPrice,
            sell.initialQuantity,
        )

    @Test
    fun `역할이 바뀐 P7 주문의 수수료 나머지를 이월하고 P8 매도 잔량만 반환한다`() {
        val buy = reserve.open(p7, OrderId("buy"), UserId("A"), Side.BUY, Price(1_001), Quantity(3), oldRates)
        assertEquals(Amount(3_005), buy.reservedAmount)
        val first = fill.calculate(p7, buy, Price(1_000), Quantity(1), LiquidityRole.TAKER)
        val maker = first.updatedReservation
        assertEquals(Amount(1), first.holdAmountToRelease)
        assertEquals(Amount(2_004), maker.remainingAmount)
        assertEquals(FeeRemainder(500_000), maker.feeRemainder)

        fun direct(terms: MarketDefinition?) =
            settlement.calculateForParticipants(
                order,
                p8,
                DirectFill(trade(maker, 2), maker, sell, makerMarket = terms) { user, asset ->
                    val reservation = if (user == sell.userId) sell else maker
                    if (reservation.assetId == asset) hold(reservation) else Balance(user, asset, Amount.ZERO, Amount.ZERO)
                },
            )

        assertFailsWith<IllegalArgumentException> { direct(null) }
        assertFailsWith<IllegalArgumentException> { direct(p8) }
        assertFailsWith<IllegalArgumentException> { direct(p7.copy(baseAssetId = AssetId("X"))) }
        val candidate = direct(p7)
        val second = candidate.settlements.single()
        assertEquals(Amount(1), second.makerPlan.actualFeeAmount)
        assertEquals(Amount(1), second.makerPlan.holdAmountToRelease)
        assertEquals(Amount(1), second.takerPlan.actualFeeAmount)
        assertEquals(Amount(2_001), second.takerPlan.creditAmount)
        assertEquals(
            Amount(2),
            second.takerPlan.updatedReservation
                .release()
                .releasedAmount,
        )
        val indexed =
            settlement.calculate(
                order,
                p8,
                listOf(trade(maker, 2)),
                listOf(sell, maker),
                listOf(hold(maker), hold(sell)),
                makerMarkets = mapOf(TradingOrderKey(maker) to p7),
            )
        assertEquals(candidate.balanceChanges, indexed.balanceChanges)
        assertEquals(candidate.reservationChanges, indexed.reservationChanges)
        assertEquals(
            second.transaction.postings,
            indexed.settlements
                .single()
                .transaction.postings,
        )
    }

    @Test
    fun `다건 정산은 각 maker별 최초 조건으로 예약을 검증한다`() {
        val first = reserve.open(p7, OrderId("a"), UserId("A"), Side.BUY, Price(1_005), Quantity(1), oldRates)
        val second = reserve.open(p7, OrderId("c"), UserId("C"), Side.BUY, Price(1_001), Quantity(1), oldRates)
        val participants = listOf(sell, first, second)
        val makers = mapOf(TradingOrderKey(first) to p7.copy(priceTick = 5, rules = OrderRules(listOf(PriceTickBand(5, 5)), null, null)))

        fun calculate(terms: Map<TradingOrderKey, MarketDefinition>) =
            settlement.calculate(
                order,
                p8,
                listOf(trade(first, 3), trade(second, 4)),
                participants,
                participants.map(::hold),
                makerMarkets = terms,
            )
        assertFailsWith<IllegalArgumentException> { calculate(makers) }
        val candidate = calculate(makers + (TradingOrderKey(second) to p7))
        val last = candidate.settlements.last().takerPlan
        assertEquals(Amount(1), last.actualFeeAmount)
        assertEquals(Quantity(2), last.updatedReservation.remainingQuantity)
    }

    @Test
    fun `최초 발행 뒤에도 발행 전에 접수한 매수 주문은 기존 5005원과 기존 요율로 정산한다`() {
        val initialMarket =
            MarketDefinition(
                MarketId("BTC-KRW"),
                AssetId("BTC"),
                AssetId("KRW"),
                8,
                100_000_000,
                1,
                rules =
                    OrderRules.initial(
                        AssetId("KRW"),
                        8,
                        listOf(PriceTickBand(10_000_000_000, 100_000_000), PriceTickBand(500_000_000_000, 500_000_000)),
                        500_000_000_000,
                        100_000_000_000_000_000,
                    ),
            )
        val active =
            initialMarket.copy(
                priceTick = 1_000_000_000,
                entryStep = 100_000_000,
                rules = OrderRules(listOf(PriceTickBand(1_000_000_000, 1_000_000_000)), 500_000_000_000, 1_000_000_000_000),
            )
        val oldPrice = Price(500_500_000_000)
        val quantity = Quantity(100_000_000)
        assertFailsWith<IllegalArgumentException> { active.requireInitialLimit(oldPrice, quantity) }
        val maker = reserve.open(initialMarket, OrderId("old"), UserId("old"), Side.BUY, oldPrice, quantity, oldRates)
        val taker = reserve.open(active, OrderId("new"), UserId("new"), Side.SELL, Price(500_000_000_000), quantity, newRates)
        val input =
            order.copy(
                marketId = active.marketId,
                orderId = taker.orderId,
                userId = taker.userId,
                price = taker.limitPrice,
                quantity = quantity,
            )
        val event =
            SettlementExecution(
                active.marketId,
                1,
                maker.orderId,
                taker.orderId,
                maker.userId,
                taker.userId,
                Side.SELL,
                oldPrice,
                quantity,
                "old-fill",
                Instant.EPOCH,
            )
        val result =
            settlement
                .calculate(
                    input,
                    active,
                    listOf(event),
                    listOf(maker, taker),
                    listOf(hold(maker), hold(taker)),
                    makerMarkets = mapOf(TradingOrderKey(maker) to initialMarket),
                ).settlements
                .single()
        assertEquals(Amount(150_150_000), result.makerPlan.actualFeeAmount)
        assertEquals(Amount(400_400_000), result.takerPlan.actualFeeAmount)
        assertEquals(Amount(100_100_000), result.makerPlan.holdAmountToRelease)
        assertEquals(Amount(500_099_600_000), result.takerPlan.creditAmount)
    }

    private fun hold(reservation: OrderReservation) =
        Balance(reservation.userId, reservation.assetId, Amount.ZERO, reservation.remainingAmount)

    private fun trade(
        maker: OrderReservation,
        sequence: Long,
    ) = SettlementExecution(
        market,
        sequence,
        maker.orderId,
        sell.orderId,
        maker.userId,
        sell.userId,
        sell.side,
        requireNotNull(maker.limitPrice),
        requireNotNull(maker.remainingQuantity),
        "trade-$sequence",
        Instant.EPOCH,
    )
}
