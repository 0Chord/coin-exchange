package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.application.model.ConfiguredMarket
import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.market.fixture.MarketFixtures
import com.exchange.core.api.trading.infrastructure.aeron.cli.FundingNodeFields
import com.exchange.core.api.trading.infrastructure.aeron.cli.TradingValueFields
import com.exchange.core.api.trading.infrastructure.aeron.service.FundingObservation
import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceResultPayload
import com.exchange.core.api.trading.infrastructure.codec.admissionCommand
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.runtime.TradingState
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 실제 State의 불변 관찰을 펼친 출력이 원본·과거 후보·거절과 실제 전표를 구별하는지 확인한다. */
class DevelopmentFundingEventsTest {
    private val config =
        DevelopmentFundingSettings(Path.of("/tmp/event-projection"), markets = MarketFixtures.btcOnly, runId = "projection")
    private val openingTime = Instant.parse("2026-10-21T00:00:00.123456789Z")
    private val firstTime = Instant.parse("2026-10-21T00:00:01.123456789Z")
    private val secondTime = Instant.parse("2026-10-21T00:00:02.123456789Z")

    @Test
    fun `단일 마켓 READY는 주입한 BTC의 전체 정의와 정책을 담는다`() {
        assertEquals(tree(listOf(expectedMarket() + ("feePolicy" to expectedPolicy()))), tree(TradingValueFields.markets(config.markets)))
    }

    @Test
    fun `READY 전체 목록은 입력 순서와 무관하게 정렬되고 등록 목록은 바꿀 수 없다`() {
        val btc = MarketFixtures.btcUsdt
        val sui =
            btc.copy(
                market = MarketDefinition(MarketId("SUI-USDT"), AssetId("SUI"), AssetId("USDT"), 9),
                feePolicySnapshot = btc.feePolicySnapshot.copy(scheduleVersion = 2),
            )
        val source = mutableListOf(sui, btc)
        val markets = MarketRegistry(source)
        source.clear()

        assertEquals(listOf(btc, sui), markets.all())
        assertFailsWith<UnsupportedOperationException> { (markets.all() as MutableList<ConfiguredMarket>).clear() }
        val expectedSui =
            mapOf(
                "marketId" to "SUI-USDT",
                "baseAssetId" to "SUI",
                "quoteAssetId" to "USDT",
                "baseQuantityScale" to 9,
                "priceTick" to 1L,
                "quantityStep" to 1_000_000_000L,
                "feePolicy" to (expectedPolicy() + ("scheduleVersion" to 2)),
            )
        assertEquals(
            tree(listOf(expectedMarket() + ("feePolicy" to expectedPolicy()), expectedSui)),
            tree(TradingValueFields.markets(markets)),
        )
        assertEquals(TradingValueFields.markets(MarketRegistry(listOf(btc, sui))), TradingValueFields.markets(markets))
    }

    @Test
    fun `시장별 단위는 READY와 접수 후보 및 원본 요청의 전체 관찰에 남는다`() {
        val market = MarketFixtures.btcUsdt.market.copy(priceTick = 100, quantityStep = 1_000_000)
        val context = MarketFixtures.btcUsdt.copy(market = market)
        val expected = expectedMarket() + mapOf("priceTick" to 100L, "quantityStep" to 1_000_000L)

        assertEquals(
            tree(listOf(expected + ("feePolicy" to expectedPolicy()))),
            tree(TradingValueFields.markets(MarketRegistry(listOf(context)))),
        )
        val event = applyOrder(preparedState(), command().copy(market = market), 256)

        assertEquals(tree(expected), event.at("/state/pendingOrders/0/candidate/market"))
        assertEquals(tree(expected), event.at("/state/requests/0/market"))
    }

    @Test
    fun `검증 진입점만 잘못된 메시지 개수를 출력한다`() {
        val observation = FundingObservation(128, null, null, malformedMessages = 1, replyStatus = "MALFORMED_OR_UNSUPPORTED")
        val development = FundingNodeFields.applied(config, observation)
        val verification = fundingVerificationAppliedFields(config, observation)

        assertFalse(development.containsKey("malformedMessages"))
        assertEquals(development, verification - "malformedMessages")
        assertEquals(1L, verification["malformedMessages"])
    }

    @Test
    fun `자금 관찰은 기존 필드와 OPENING의 전체 시각을 유지한다`() {
        val state = emptyState()
        val prepared =
            state.prepareDevelopmentBalance(
                OpeningBalance("P1", UserId("U1"), AssetId("USDT"), Amount(1_000_000_000)),
                "L-OPEN-1",
                openingTime,
            )
        val event =
            tree(
                FundingNodeFields.applied(
                    config,
                    FundingObservation(128, state.snapshot(), DevelopmentBalanceResultPayload.Prepared(prepared), appliedRole = "LEADER"),
                ),
            )

        assertEquals("FUNDING", event.path("inputKind").asString())
        assertEquals("P1", event.path("preparationId").asString())
        assertEquals("U1", event.path("userId").asString())
        assertEquals(false, event.at("/result/alreadyPrepared").asBoolean())
        assertEquals(event.path("result"), event.at("/state/preparations/0"))
        assertEquals(tree(listOf(balance("USDT", 1_000_000_000, 0))), event.at("/state/balances"))
        assertEquals(0, event.at("/state/pendingOrders").size())
        assertEquals(0, event.at("/state/requests").size())
        val transaction = event.at("/state/transactions/0")
        assertEquals("OPENING:P1", transaction.path("sourceEventId").asString())
        assertEquals(openingTime.toString(), transaction.path("occurredAt").asString())
        assertEquals(openingTime.epochSecond, transaction.path("occurredAtEpochSecond").asLong())
        assertEquals(123_456_789, transaction.path("occurredAtNano").asInt())
    }

    @Test
    fun `두 BUY 뒤 현재 잔고와 O1 당시 후보를 나누고 실제 순서와 최초 결과를 보존한다`() {
        val state = preparedState()
        val first = command()
        val firstEvent = applyOrder(state, first, 256)
        val second = command("R2", "O2", 100_000_000, secondTime)
        val event = applyOrder(state, second, 384)
        val pending = event.at("/state/pendingOrders")

        assertEquals("ORDER", event.path("inputKind").asString())
        assertEquals("U1", event.path("userId").asString())
        assertEquals("R2", event.path("requestId").asString())
        assertEquals("O2", event.path("orderId").asString())
        assertEquals("BTC-USDT", event.path("marketId").asString())
        assertEquals(listOf("O1", "O2"), pending.toList().map { it.at("/candidate/order/orderId").asString() })
        assertEquals(listOf(1L, 2L), pending.toList().map { it.path("sequence").asLong() })
        assertEquals(firstEvent.at("/state/pendingOrders/0"), pending.path(0))
        assertEquals(tree(listOf(balance("USDT", 600_000_000, 400_000_000))), event.at("/state/balances"))
        val candidate = pending.path(0).path("candidate")
        assertEquals(tree(balance("USDT", 1_000_000_000, 0)), candidate.path("previousBalance"))
        assertEquals(tree(balance("USDT", 700_000_000, 300_000_000)), candidate.path("nextBalance"))
        assertEquals(
            tree(
                mapOf(
                    "marketId" to "BTC-USDT",
                    "orderId" to "O1",
                    "userId" to "U1",
                    "side" to "BUY",
                    "orderType" to "LIMIT",
                    "timeInForce" to "GTC",
                    "price" to 100_000_000L,
                    "quantity" to 300_000_000L,
                ),
            ),
            candidate.path("order"),
        )
        assertEquals(tree(expectedMarket()), candidate.path("market"))
        assertEquals(tree(expectedPolicy()), candidate.path("feePolicy"))
        assertEquals(tree(reservation("BUY", "USDT", 300_000_000, 300_000_000)), candidate.path("reservation"))
        assertEquals(
            "RESERVE:v1:dd2c94ecf984651e09ce084d6492c1b1b5c51256a807608ef55966c9bc56e47e",
            candidate.at("/reserveTransaction/sourceEventId").asString(),
        )
        assertEquals(
            tree(
                listOf(
                    posting("USER:U1:USDT:AVAILABLE", "USDT", "DEBIT", 300_000_000),
                    posting("USER:U1:USDT:HOLD", "USDT", "CREDIT", 300_000_000),
                ),
            ),
            candidate.at("/reserveTransaction/postings"),
        )
        assertEquals(3, event.at("/state/transactions").size())
        assertEquals(pending.path(0), event.at("/state/requests/0/result/record"))
        assertEquals(pending.path(1), event.at("/state/requests/1/result/record"))
        assertEquals("L-RESERVE-1", event.at("/state/requests/0/ledgerTransactionId").asString())
        assertEquals(firstTime.toString(), event.at("/state/requests/0/occurredAt").asString())
        assertEquals(firstTime.epochSecond, event.at("/state/requests/0/occurredAtEpochSecond").asLong())
        assertEquals(123_456_789, event.at("/state/requests/0/occurredAtNano").asInt())
        assertEquals(tree(expectedMarket()), event.at("/state/requests/0/market"))
        assertEquals(tree(expectedPolicy()), event.at("/state/requests/0/feePolicy"))
        assertEquals(
            tree(
                mapOf(
                    "outcome" to "ACCEPTED",
                    "userId" to "U1",
                    "requestId" to "R2",
                    "marketId" to "BTC-USDT",
                    "orderId" to "O2",
                    "sequence" to 2L,
                ),
            ),
            event.path("result"),
        )
    }

    @Test
    fun `시장가 BUY 거절 관찰도 예산 원문과 비어 있는 가격 수량을 보존한다`() {
        val original = command()
        val marketBuy =
            original.copy(
                order =
                    original.order.copy(
                        orderType = OrderType.MARKET,
                        timeInForce = TimeInForce.IOC,
                        price = null,
                        quantity = null,
                        quoteBudget = Amount(300_000_000),
                    ),
            )

        val event = applyOrder(preparedState(), marketBuy, 256)

        assertEquals("UNSUPPORTED_ORDER_CONDITION", event.at("/result/reason").asString())
        assertEquals(
            tree(
                mapOf(
                    "marketId" to "BTC-USDT",
                    "orderId" to "O1",
                    "userId" to "U1",
                    "side" to "BUY",
                    "orderType" to "MARKET",
                    "timeInForce" to "IOC",
                    "price" to null,
                    "quantity" to null,
                    "quoteBudget" to 300_000_000L,
                ),
            ),
            event.at("/state/requests/0/order"),
        )
        assertEquals(0, event.at("/state/pendingOrders").size())
        assertEquals(tree(listOf(balance("USDT", 1_000_000_000, 0))), event.at("/state/balances"))
    }

    @Test
    fun `부족 거절은 최초 원본과 문맥을 남기며 제출한 원장 ID로 실제 전표를 만들지 않는다`() {
        val state = preparedState()
        val before = applyOrder(state, command(), 256)
        val event = applyOrder(state, command("R2", "O2", 800_000_000, secondTime), 384)

        for (field in listOf("balances", "pendingOrders", "transactions", "lastSequence")) {
            assertEquals(before.at("/state/$field"), event.at("/state/$field"), field)
        }
        assertEquals(2, event.at("/state/requests").size())
        val rejected = event.at("/state/requests/1")
        assertEquals("R2", rejected.path("requestId").asString())
        assertEquals("O2", rejected.at("/order/orderId").asString())
        assertEquals(800_000_000L, rejected.at("/order/quantity").asLong())
        assertEquals(tree(expectedMarket()), rejected.path("market"))
        assertEquals(tree(expectedPolicy()), rejected.path("feePolicy"))
        assertEquals("L-RESERVE-2", rejected.path("ledgerTransactionId").asString())
        assertEquals(secondTime.toString(), rejected.path("occurredAt").asString())
        assertEquals(secondTime.epochSecond, rejected.path("occurredAtEpochSecond").asLong())
        assertEquals(123_456_789, rejected.path("occurredAtNano").asInt())
        val reason =
            mapOf(
                "outcome" to "REJECTED",
                "reason" to "INSUFFICIENT_BALANCE",
                "insufficientBalance" to
                    mapOf("assetId" to "USDT", "available" to 700_000_000L, "required" to 800_000_000L, "shortfall" to 100_000_000L),
            )
        assertEquals(tree(reason), rejected.path("result"))
        assertEquals(
            tree(reason + mapOf("userId" to "U1", "requestId" to "R2", "marketId" to "BTC-USDT", "orderId" to "O2")),
            event.path("result"),
        )
        assertTrue(event.at("/state/transactions").none { it.path("transactionId").asString() == "L-RESERVE-2" })
        assertFalse(event.path("result").has("candidate"))
    }

    @Test
    fun `SELL 관찰은 BTC 예약과 영 수수료를 펼치며 존재하지 않는 USDT 잔고를 추가하지 않는다`() {
        val state = preparedState("BTC", 300_000_000)
        val command = command(quantity = 200_000_000).let { it.copy(order = it.order.copy(side = Side.SELL)) }
        val event = applyOrder(state, command, 256)

        assertEquals(tree(listOf(balance("BTC", 100_000_000, 200_000_000))), event.at("/state/balances"))
        assertEquals(tree(reservation("SELL", "BTC", 200_000_000, 200_000_000)), event.at("/state/pendingOrders/0/candidate/reservation"))
        assertEquals(0L, event.at("/state/pendingOrders/0/candidate/reservation/feeRemainder").asLong())
        assertTrue(event.at("/state/pendingOrders/0/candidate/reservation/releasedAmount").isNull)
    }

    @Test
    fun `실행이 끝나 처리 대기에서 빠져도 실제 RESERVE 원장은 관찰에 남는다`() {
        val state = preparedState("BTC", 100_000_000)
        val sell = command(quantity = 100_000_000).let { it.copy(order = it.order.copy(side = Side.SELL)) }
        val admitted = applyOrder(state, sell, 256)
        assertEquals(1, admitted.at("/state/pendingOrders").size())

        state.executePending(1, secondTime)
        val event =
            tree(
                FundingNodeFields.applied(
                    config,
                    FundingObservation(384, state.snapshot(), null, appliedRole = "LEADER", executionSequence = 1),
                ),
            )

        assertEquals("EXECUTION", event.path("inputKind").asString())
        assertEquals(0, event.at("/state/pendingOrders").size())
        assertEquals(tree(listOf(balance("BTC", 0, 100_000_000))), event.at("/state/balances"))
        assertEquals(admitted.at("/state/transactions"), event.at("/state/transactions"))
        assertEquals(
            listOf("L-OPEN-1", "L-RESERVE-1"),
            event.at("/state/transactions").toList().map { it.path("transactionId").asString() },
        )
        assertEquals(admitted.at("/state/requests"), event.at("/state/requests"), "최초 접수 기록은 실행 후에도 바뀌지 않는다")
    }

    private fun emptyState(): TradingState = tradingState()

    private fun preparedState(
        asset: String = "USDT",
        amount: Long = 1_000_000_000,
    ): TradingState =
        emptyState().apply {
            prepareDevelopmentBalance(OpeningBalance("P1", UserId("U1"), AssetId(asset), Amount(amount)), "L-OPEN-1", openingTime)
        }

    private fun command(
        requestId: String = "R1",
        orderId: String = "O1",
        quantity: Long = 300_000_000,
        occurredAt: Instant = firstTime,
    ): AdmissionCommandPayload =
        admissionCommand(requestId, orderId).let {
            it.copy(
                order = it.order.copy(userId = UserId("U1"), quantity = Quantity(quantity)),
                ledgerTransactionId = "L-RESERVE-${orderId.drop(1)}",
                occurredAt = occurredAt,
            )
        }

    private fun applyOrder(
        state: TradingState,
        command: AdmissionCommandPayload,
        position: Long,
    ): JsonNode {
        val result =
            AdmissionResultPayload.from(
                command,
                state.admit(
                    command.requestId,
                    command.order,
                    command.market,
                    command.feePolicySnapshot,
                    command.ledgerTransactionId,
                    command.occurredAt,
                ),
            )
        return tree(
            FundingNodeFields.applied(
                config,
                FundingObservation(position, state.snapshot(), null, admissionResult = result, appliedRole = "LEADER"),
            ),
        )
    }

    private fun balance(
        asset: String,
        available: Long,
        hold: Long,
    ): Map<String, Any> = mapOf("userId" to "U1", "assetId" to asset, "available" to available, "hold" to hold)

    private fun expectedMarket(): Map<String, Any> =
        mapOf(
            "marketId" to "BTC-USDT",
            "baseAssetId" to "BTC",
            "quoteAssetId" to "USDT",
            "baseQuantityScale" to 8,
            "priceTick" to 1L,
            "quantityStep" to 100_000_000L,
        )

    private fun expectedPolicy(): Map<String, Any> =
        mapOf(
            "productType" to "SPOT",
            "feeTier" to "NORMAL",
            "scheduleVersion" to 1,
            "makerPartsPerMillion" to 0L,
            "takerPartsPerMillion" to 0L,
        )

    private fun reservation(
        side: String,
        asset: String,
        quantity: Long,
        amount: Long,
    ): Map<String, Any?> =
        mapOf(
            "marketId" to "BTC-USDT",
            "orderId" to "O1",
            "userId" to "U1",
            "side" to side,
            "assetId" to asset,
            "limitPrice" to 100_000_000L,
            "initialQuantity" to quantity,
            "remainingQuantity" to quantity,
            "reservedAmount" to amount,
            "remainingAmount" to amount,
            "feePolicy" to expectedPolicy(),
            "initialFeeReserveAmount" to 0L,
            "remainingFeeReserveAmount" to 0L,
            "status" to "ACTIVE",
            "feeRemainder" to 0L,
            "releasedAmount" to null,
        )

    private fun posting(
        account: String,
        asset: String,
        side: String,
        amount: Long,
    ): Map<String, Any> = mapOf("accountId" to account, "assetId" to asset, "side" to side, "amount" to amount)

    private fun tree(value: Any): JsonNode = jacksonObjectMapper().let { it.readTree(it.writeValueAsString(value)) }
}
