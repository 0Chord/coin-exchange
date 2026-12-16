package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.cli.DevelopmentOrderCommand
import com.exchange.core.common.MarketId
import com.exchange.core.order.Side
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DevelopmentMarketSelectionTest {
    private lateinit var database: MarketConfigurationDatabase
    private lateinit var environment: Map<String, String>
    private lateinit var suiEnvironment: Map<String, String>
    private lateinit var invalidEnvironment: Map<String, String>

    @BeforeAll
    fun startDatabase() {
        database = MarketConfigurationDatabase()
        environment = baseEnvironment + database.register("[$BTC_MARKET,$SUI_MARKET]")
        suiEnvironment = baseEnvironment + database.register("[$SUI_MARKET]")
        invalidEnvironment = baseEnvironment + database.register("[]")
    }

    @AfterAll
    fun stopDatabase() {
        if (::database.isInitialized) database.close()
    }

    @Test
    fun `두 실행 모드에서 선택한 SUI의 정의 정책 수량을 함께 보낸다`() {
        listOf(false, true).forEach { structured ->
            listOf("BUY", "SELL").forEach { side ->
                val invocation = DevelopmentOrderCommand.parse(arguments(structured, side) + arrayOf("--market", "SUI-USDT"), environment)
                val command = invocation.command
                assertEquals(MarketId("SUI-USDT"), command.order.marketId)
                assertEquals(command.order.marketId, command.market.marketId)
                assertEquals("SUI", command.market.baseAssetId.value)
                assertEquals("USDT", command.market.quoteAssetId.value)
                assertEquals(9, command.market.baseAssetScale)
                assertEquals(2L, command.feePolicySnapshot.scheduleVersion)
                assertEquals(25_000_000_000L, requireNotNull(command.order.quantity).value)
                assertEquals(20_000_000L, requireNotNull(command.order.price).value)
                assertEquals(Side.valueOf(side), command.order.side)
            }
        }
    }

    @Test
    fun `DB의 잘못된 마켓 설정은 로컬과 환경 모드 모두에서 기본 BTC로 대체하지 않는다`() {
        listOf(false, true).forEach { structured ->
            val error =
                assertFailsWith<IllegalArgumentException> {
                    DevelopmentOrderCommand.parse(arguments(structured), invalidEnvironment)
                }
            assertTrue(error.message.orEmpty().contains("마켓 배열"), error.message)
        }
    }

    @Test
    fun `선택 생략은 BTC이고 단일 SUI 등록에서도 명시 선택이 필요하다`() {
        listOf(false, true).forEach { structured ->
            assertEquals(
                "BTC-USDT",
                DevelopmentOrderCommand
                    .parse(arguments(structured), environment)
                    .command.order.marketId.value,
            )
            assertEquals(
                "BTC-USDT",
                DevelopmentOrderCommand
                    .parse(arguments(structured), baseEnvironment)
                    .command.order.marketId.value,
            )
            assertFailsWith<IllegalArgumentException> { DevelopmentOrderCommand.parse(arguments(structured), suiEnvironment) }
            assertEquals(
                "SUI-USDT",
                DevelopmentOrderCommand
                    .parse(
                        arguments(structured) + arrayOf("--market", "SUI-USDT"),
                        suiEnvironment,
                    ).command.order.marketId.value,
            )
        }
    }

    @Test
    fun `선택 정책 버전만 덮어쓰고 등록된 SUI 정책은 바꾸지 않는다`() {
        listOf(false, true).forEach { structured ->
            val invocation = DevelopmentOrderCommand.parse(arguments(structured) + arrayOf("3", "--market", "SUI-USDT"), environment)
            assertEquals(3L, invocation.command.feePolicySnapshot.scheduleVersion)
            assertEquals(
                2L,
                invocation.config.markets[MarketId("SUI-USDT")]
                    ?.feePolicySnapshot
                    ?.scheduleVersion,
            )
            assertEquals(9, invocation.command.market.baseAssetScale)
        }
    }

    @Test
    fun `미등록 선택 누락 중복 오위치 옵션은 거절한다`() {
        listOf(false, true).forEach { structured ->
            val args = arguments(structured)
            listOf(
                args + arrayOf("--market", "ETH-USDT"),
                args + "--market",
                args + arrayOf("--market", ""),
                args + arrayOf("--market", "--unknown"),
                args + arrayOf("--market", "SUI-USDT", "2"),
                args + arrayOf("--market", "SUI-USDT", "--market", "BTC-USDT"),
                args + "--unknown",
                arrayOf("--market", "SUI-USDT") + args,
            ).forEach { invalid -> assertFailsWith<IllegalArgumentException> { DevelopmentOrderCommand.parse(invalid, environment) } }
        }
    }

    private fun arguments(
        structured: Boolean,
        side: String = "BUY",
    ): Array<String> =
        (if (structured) arrayOf("--cluster-env") else arrayOf("/tmp/market-selection", "19700")) +
            arrayOf("R1", "U1", "O1", side, "20000000", "25000000000", "L1", "2026-10-22T00:00:00Z")

    private val baseEnvironment =
        mapOf(
            "FUNDING_RUN_ROOT" to "/tmp/market-selection",
            "FUNDING_HOST" to "127.0.0.1",
            "FUNDING_MEMBERS" to "0,127.0.0.1:19700,127.0.0.1:19701,127.0.0.1:19702,127.0.0.1:19703,127.0.0.1:19704",
            "FUNDING_RUN_ID" to "selection",
        )

    companion object {
        private val BTC_MARKET =
            """
            {"marketId":"BTC-USDT","baseAssetId":"BTC","quoteAssetId":"USDT","baseQuantityScale":8,
              "feePolicy":{"productType":"SPOT","feeTier":"NORMAL","scheduleVersion":1,"makerPartsPerMillion":0,"takerPartsPerMillion":0}}
            """.trimIndent()
        private val SUI_MARKET =
            """
            {"marketId":"SUI-USDT","baseAssetId":"SUI","quoteAssetId":"USDT","baseQuantityScale":9,
              "feePolicy":{"productType":"SPOT","feeTier":"NORMAL","scheduleVersion":2,"makerPartsPerMillion":0,"takerPartsPerMillion":0}}
            """.trimIndent()
    }
}
