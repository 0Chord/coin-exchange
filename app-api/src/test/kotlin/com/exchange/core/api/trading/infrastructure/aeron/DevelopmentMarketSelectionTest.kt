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
        environment = baseEnvironment + database.register(MULTI_MARKET_DOCUMENT)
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
    fun `여러 마켓에서 선택을 생략하면 임의로 고르지 않고 옵션을 안내한다`() {
        listOf(false, true).forEach { structured ->
            val error = assertFailsWith<IllegalArgumentException> { DevelopmentOrderCommand.parse(arguments(structured), environment) }
            assertTrue(error.message.orEmpty().contains("--market"), error.message)
        }
    }

    @Test
    fun `마켓을 생략하면 유일하게 등록된 SUI의 정의와 정책을 사용한다`() {
        listOf(false, true).forEach { structured ->
            val implicit = DevelopmentOrderCommand.parse(arguments(structured), suiEnvironment)
            val explicit = DevelopmentOrderCommand.parse(arguments(structured) + arrayOf("--market", "SUI-USDT"), suiEnvironment)
            assertEquals(MarketId("SUI-USDT"), implicit.command.order.marketId)
            assertEquals(2L, implicit.command.feePolicySnapshot.scheduleVersion)
            assertEquals(explicit.command, implicit.command)
        }
    }

    @Test
    fun `단일 마켓에서도 명시한 미등록 마켓을 다른 마켓으로 대체하지 않는다`() {
        listOf(false, true).forEach { structured ->
            val error =
                assertFailsWith<IllegalArgumentException> {
                    DevelopmentOrderCommand.parse(arguments(structured) + arrayOf("--market", "BTC-USDT"), suiEnvironment)
                }
            assertTrue(error.message.orEmpty().contains("BTC-USDT"), error.message)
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
        private val SUI_MARKET =
            """
            {"marketId":"SUI-USDT","baseAssetId":"SUI","quoteAssetId":"USDT","baseQuantityScale":9,
              "feePolicy":{"productType":"SPOT","feeTier":"NORMAL","scheduleVersion":2,"makerPartsPerMillion":0,"takerPartsPerMillion":0}}
            """.trimIndent()
    }
}
