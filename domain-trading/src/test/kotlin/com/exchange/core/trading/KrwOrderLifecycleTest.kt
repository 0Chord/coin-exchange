package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.OrderAdmissionResult.Reason
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.CancelCode
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.CancelReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class KrwOrderLifecycleTest {
    private val krw = AssetId("KRW")
    private val rules =
        OrderRules.initial(
            krw,
            8,
            listOf(
                PriceTickBand(1, 1),
                PriceTickBand(1_000, 10),
                PriceTickBand(10_000_000_000, 100_000_000),
                PriceTickBand(500_000_000_000, 500_000_000),
                PriceTickBand(100_000_000_000_000, 100_000_000_000),
            ),
            500_000_000_000,
            100_000_000_000_000_000,
        )
    private val btc = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), krw, 8, 100_000_000, 1, 1_000, rules)
    private val pepe = MarketDefinition(MarketId("PEPE-KRW"), AssetId("PEPE"), krw, 0, 1, 1, 1_000, rules)
    private val price = 10_000_000_000_000_000L
    private val min = 500_000_000_000L
    private val max = 100_000_000_000_000_000L

    private fun fixture(feePpm: Long = 333) =
        FundsResultTestFixture(
            makerPpm = feePpm,
            takerPpm = feePpm,
            inputContractVersion = 2,
            firstMarket = btc,
            secondMarket = pepe,
        )

    @Test
    fun `지정가 모든 주문 조건과 양쪽 방향에서 금액 위반은 예약 전에 거절하고 재전송 결과를 고정한다`() {
        for (side in Side.entries) {
            val f = fixture()
            val funds = f.owner()
            val asset = if (side == Side.BUY) krw else btc.baseAssetId
            f.fund(funds, f.buyer, asset, 100)
            funds.rotateEpoch(f.buyer, 0, 0)
            var sequence = 0L
            for (tif in TimeInForce.entries) {
                val deadline = if (tif == TimeInForce.GTD) f.at.plusSeconds(1).toEpochMilli() else null
                for (size in listOf(4_999L, 1_000_000_001L)) {
                    val intent =
                        OrderIntent(
                            btc.marketId,
                            7,
                            side,
                            OrderType.LIMIT,
                            tif,
                            Price(price),
                            Quantity(size),
                            expiresAtEpochMillis = deadline,
                        )
                    val token = RequestToken(f.buyer, 0, 1, ++sequence)
                    val reply =
                        assertIs<AdmissionReply.Recorded>(funds.admit(token, intent, f.at, allowLimitIoc = true, allowLimitFok = true))
                    assertEquals(AdmissionCode.REJECTED, reply.receipt.code)
                    assertEquals(Reason.ORDER_AMOUNT_OUT_OF_RANGE, reply.receipt.reason)
                    assertEquals(reply.copy(newlyRecorded = false), funds.admit(token, intent, f.at.plusSeconds(2)))
                }
            }
            f.assertBalance(funds, f.buyer, asset, 100)
            assertEquals(0L, funds.progress().lastAdmissionSequence)
            assertEquals(0, funds.fundsRecoveryState().dispatch.activeOrders)
        }
    }

    @Test
    fun `시장가 매수는 수수료 포함 지출액 경계를 접수 전후 복원 뒤에도 지킨다`() {
        val f = fixture()
        val funds = f.owner()
        f.fund(funds, f.buyer, krw, max + min)
        funds.rotateEpoch(f.buyer, 0, 0)
        for ((index, amount) in listOf(min - 1, max + 1, min, max).withIndex()) {
            val intent = OrderIntent(pepe.marketId, 7, Side.BUY, OrderType.MARKET, TimeInForce.IOC, null, null, Amount(amount))
            val token = RequestToken(f.buyer, 0, 1, index + 1L)
            val reply = assertIs<AdmissionReply.Recorded>(funds.admit(token, intent, f.at))
            if (index < 2) {
                assertEquals(Reason.ORDER_AMOUNT_OUT_OF_RANGE, reply.receipt.reason)
            } else {
                assertEquals(AdmissionCode.ACCEPTED, reply.receipt.code)
            }
            val restored = f.owner(false).also { it.restoreFundsRecoveryState(funds.fundsRecoveryState(), f.calculator) }
            assertEquals(reply.copy(newlyRecorded = false), restored.admit(token, intent, f.at))
            f.assertSame(funds.fundsRecoveryState(), restored.fundsRecoveryState())
        }
        f.assertBalance(funds, f.buyer, krw, 0, max + min)
        f.assertConserved(funds)
    }

    @Test
    fun `원화 잔고를 두 마켓이 공유하고 최저 금액의 지정가에 수수료도 따로 예약한다`() {
        val f = fixture()
        val funds = f.owner()
        val total = min + 166_500_000
        f.fund(funds, f.buyer, krw, total)
        val first = f.admit(funds, 1, price = price, quantity = 5_000)
        assertEquals(Amount(total), first.reservation.reservedAmount)
        val next = OrderIntent(pepe.marketId, 7, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(6_000), Quantity(83_333_334))
        val rejected = assertIs<AdmissionReply.Recorded>(funds.admit(RequestToken(f.buyer, 0, 1, 2), next, f.at))
        assertEquals(Reason.INSUFFICIENT_BALANCE, rejected.receipt.reason)
        f.assertBalance(funds, f.buyer, krw, 0, total)
        f.assertConserved(funds)
    }

    @Test
    fun `1원 남은 BTC 매수는 양쪽 엔진 복원 뒤 한 번만 취소하고 수수료 예약도 반환한다`() {
        val f = fixture()
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, krw, 2 * min)
        f.fund(funds, f.seller, btc.baseAssetId, 5_000)
        val buy = f.admit(funds, 1, price = price, quantity = 5_001)
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, f.match(matching, buy)).status)
        val sell = f.admit(funds, 1, f.seller, Side.SELL, price, 5_000)
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, f.match(matching, sell)).status)
        val held = 100_033_300L
        f.assertBalance(funds, f.buyer, krw, min - 166_500_000 - held, held)
        f.assertBalance(funds, f.seller, krw, min - 166_500_000)
        f.assertBalance(funds, f.buyer, btc.baseAssetId, 5_000)
        val state = matching.recoveryState()
        val resumed = ReservedMatchingState(state.configuration).also { it.restore(state) }
        val restored = f.owner(false).also { it.restoreFundsRecoveryState(funds.fundsRecoveryState(), f.calculator) }
        val token = RequestToken(f.buyer, 0, 1, 2)
        val cancel = CancelIntent(btc.marketId, buy.order.orderId, 7)
        val accepted = assertIs<CancelReply.Recorded>(restored.admitCancel(token, cancel))
        assertEquals(CancelCode.ACCEPTED, accepted.receipt.code)
        val cancellation = restored.pendingDispatch(f.configuration.stream(btc.marketId), 3, 1, 65_536).entries.single()
        val release = f.match(resumed, cancellation)
        assertEquals(FundsResultStatus.APPLIED, f.apply(restored, release).status)
        val saved = restored.fundsRecoveryState()
        assertEquals(accepted.copy(newlyRecorded = false), restored.admitCancel(token, cancel))
        assertEquals(FundsResultStatus.DUPLICATE, f.apply(restored, release).status)
        f.assertSame(saved, restored.fundsRecoveryState())
        f.assertBalance(restored, f.buyer, krw, min - 166_500_000)
        assertEquals(BigInteger.valueOf(333_000_000), saved.financial.feeRevenueByAsset[krw])
        assertTrue(saved.financial.liveOrders.isEmpty())
        f.assertConserved(restored)
    }

    @Test
    fun `호가 간격이 바뀌는 두 가격에서 나눠 체결하고 매수 지정가와의 차액과 수수료 잔여분을 돌려준다`() {
        val f = fixture()
        val funds = f.owner()
        val matching = f.matching()
        val won = 100_000_000L
        f.fund(funds, f.buyer, krw, 20_000 * won)
        f.fund(funds, f.seller, pepe.baseAssetId, 4)
        val higher = f.admit(funds, 1, f.seller, Side.SELL, 5_000 * won, 2, pepe)
        val lower = f.admit(funds, 2, f.seller, Side.SELL, 4_999 * won, 2, pepe)
        for (maker in listOf(higher, lower)) {
            assertEquals(FundsResultStatus.APPLIED, f.apply(funds, f.match(matching, maker)).status)
        }

        val buy = f.admit(funds, 1, price = 5_005 * won, quantity = 3, market = pepe)
        assertEquals(Amount(1_501_999_999_500), buy.reservation.reservedAmount)
        val result = f.match(matching, buy)
        val trades = result.events.filterIsInstance<TradeExecuted>()
        assertEquals(listOf(lower.order.orderId, higher.order.orderId), trades.map { it.makerOrderId })
        assertEquals(listOf(4_999 * won, 5_000 * won), trades.map { it.price.value })
        assertEquals(listOf(2L, 1L), trades.map { it.quantity.value })
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, result).status)
        assertEquals(FundsResultStatus.DUPLICATE, f.apply(funds, result).status)
        f.assertBalance(funds, f.buyer, krw, 499_700_566_600)
        f.assertBalance(funds, f.seller, krw, 1_499_300_566_600)
        f.assertBalance(funds, f.buyer, pepe.baseAssetId, 3)
        f.assertBalance(funds, f.seller, pepe.baseAssetId, 0, 1)
        assertEquals(BigInteger.valueOf(998_866_800), funds.fundsRecoveryState().financial.feeRevenueByAsset[krw])
        f.assertConserved(funds)
    }

    @Test
    fun `PEPE 한 개 잔량을 복원하고 추가 체결하면 이전 수수료 나머지가 다음 청구액에 들어간다`() {
        val f = fixture()
        val funds = f.owner()
        val matching = f.matching()
        f.fund(funds, f.buyer, krw, 2 * min)
        f.fund(funds, f.seller, pepe.baseAssetId, 166_666_668)
        val buy = f.admit(funds, 1, price = 6_000, quantity = 83_333_335, market = pepe)
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, f.match(matching, buy)).status)
        val first = f.admit(funds, 1, f.seller, Side.SELL, 6_000, 83_333_334, pepe)
        val partial = f.match(matching, first)
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, partial).status)
        val saved = funds.fundsRecoveryState()
        val reservation =
            saved.financial.liveOrders
                .single()
                .reservation
        assertEquals(Quantity(1), reservation.remainingQuantity)
        assertEquals(Amount(6_003), reservation.remainingAmount)
        assertEquals(FeeRemainder(332_000), reservation.feeRemainder)
        f.assertConserved(funds)
        val restored = f.owner(false).also { it.restoreFundsRecoveryState(saved, f.calculator) }
        val state = matching.recoveryState()
        val resumed = ReservedMatchingState(state.configuration).also { it.restore(state) }
        val second = f.admit(restored, 2, f.seller, Side.SELL, 6_000, 83_333_334, pepe)
        val last = f.match(resumed, second)
        assertEquals(FundsResultStatus.APPLIED, f.apply(restored, last).status)
        assertEquals(FundsResultStatus.DUPLICATE, f.apply(restored, last).status)
        f.assertBalance(restored, f.buyer, krw, 499_833_489_997)
        f.assertBalance(restored, f.seller, krw, 499_833_509_998)
        f.assertBalance(restored, f.buyer, pepe.baseAssetId, 83_333_335)
        f.assertBalance(restored, f.seller, pepe.baseAssetId, 0, 83_333_333)
        assertEquals(BigInteger.valueOf(333_000_005), restored.fundsRecoveryState().financial.feeRevenueByAsset[krw])
        f.assertConserved(restored)
    }

    @Test
    fun `한도 밖 시장가 매도는 잘못된 결과를 거부하고 복원 뒤 원수량 전부를 한 번만 반환한다`() {
        for (quantity in listOf(4_999L, 1_000_000_001L)) {
            val f = fixture()
            val funds = f.owner()
            val matching = f.matching()
            f.fund(funds, f.buyer, krw, 2 * min)
            f.fund(funds, f.seller, btc.baseAssetId, quantity)
            val bid = f.admit(funds, 1, price = price, quantity = 5_000)
            assertEquals(FundsResultStatus.APPLIED, f.apply(funds, f.match(matching, bid)).status)
            funds.rotateEpoch(f.seller, 0, 0)
            val token = RequestToken(f.seller, 0, 1, 1)
            val intent = OrderIntent(btc.marketId, 7, Side.SELL, OrderType.MARKET, TimeInForce.IOC, null, Quantity(quantity))
            val accepted = assertIs<AdmissionReply.Recorded>(funds.admit(token, intent, f.at))
            assertEquals(AdmissionCode.ACCEPTED, accepted.receipt.code)
            f.assertBalance(funds, f.seller, btc.baseAssetId, 0, quantity)
            val input = funds.pendingDispatch(f.configuration.stream(btc.marketId), 2, 1, 65_536).entries.single()
            val result = f.match(matching, input)
            val ended = assertIs<MarketOrderTerminated>(result.events.single())
            assertEquals(MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE, ended.reason)
            assertEquals(price, assertNotNull(ended.referencePrice).value)
            val saved = funds.fundsRecoveryState()
            val invalid = f.changed(result, events = listOf(ended.copy(reason = MarketOrderTerminationReason.PRICE_PROTECTION)))
            assertEquals(FundsResultStatus.INVALID_RESULT, f.apply(funds, invalid).status)
            f.assertSame(saved, funds.fundsRecoveryState())
            if (quantity == 4_999L) {
                val validPrice = Price(price + 10_000_000_000_000)
                val wrong = f.changed(result, events = listOf(ended.copy(referencePrice = validPrice)))
                assertEquals(FundsResultStatus.INVALID_RESULT, f.apply(funds, wrong).status)
                f.assertSame(saved, funds.fundsRecoveryState())
            }
            val restored = f.owner(false).also { it.restoreFundsRecoveryState(saved, f.calculator) }
            assertEquals(FundsResultStatus.APPLIED, f.apply(restored, result).status)
            assertEquals(FundsResultStatus.DUPLICATE, f.apply(restored, result).status)
            assertEquals(accepted.copy(newlyRecorded = false), restored.admit(token, intent, f.at))
            f.assertBalance(restored, f.seller, btc.baseAssetId, quantity)
            assertEquals(1, restored.fundsRecoveryState().dispatch.activeOrders)
            f.assertConserved(restored)
        }
    }
}
