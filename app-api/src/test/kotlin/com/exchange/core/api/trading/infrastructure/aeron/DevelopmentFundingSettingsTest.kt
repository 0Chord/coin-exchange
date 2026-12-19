package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.application.model.ConfiguredMarket
import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.market.fixture.MarketFixtures
import com.exchange.core.api.market.infrastructure.configuration.MarketConfigurationDocument
import com.exchange.core.api.trading.infrastructure.aeron.cli.TradingValueFields
import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.developmentClusterSettings
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DevelopmentFundingSettingsTest {
    @TempDir lateinit var directory: Path

    private val btc = MarketFixtures.btcUsdt
    private val sui =
        ConfiguredMarket(
            MarketDefinition(MarketId("SUI-USDT"), AssetId("SUI"), AssetId("USDT"), 9),
            btc.feePolicySnapshot.copy(scheduleVersion = 2),
        )
    private val members =
        (0..2).joinToString("|") { member ->
            "$member," + (0..4).joinToString(",") { "node$member:${19700 + it}" }
        }

    @Test
    fun `실행 구성과 READY 출력에서 원화 정책을 복원하고 자릿수가 없는 기존 마켓은 그대로 둔다`() {
        val krw = MarketConfigurationDocument.parse(MarketFixtures.krwRulesDocument)
        val contexts = krw.all() + btc
        val manifest =
            TradingClusterManifest(
                ClusterLineage(17, 1),
                "krw-settings",
                "a".repeat(64),
                "b".repeat(64),
                1,
                contexts.mapIndexed { index, context -> TradingMarketContext(context.market, context.feePolicySnapshot, index) },
                TradingResourceLimits(),
                configuredAssetScales = krw.assetScales,
            )
        val restored = DevelopmentFundingSettings.marketsFrom(manifest)
        assertEquals(krw.assetScales, restored.assetScales)
        assertEquals(btc, restored[btc.market.marketId])
        val ready = jacksonObjectMapper().writeValueAsString(TradingValueFields.markets(restored))
        assertEquals(restored.all(), MarketConfigurationDocument.parse(ready).all())
    }

    @Test
    fun `원화 호가 정책과 고정 호가를 함께 쓰는 READY 출력은 두 마켓의 자릿수와 보호 비율을 보존한다`() {
        val (btcKrw, pepeKrw) = MarketConfigurationDocument.parse(MarketFixtures.krwRulesDocument).all()
        val fixed =
            pepeKrw.copy(
                market = pepeKrw.market.copy(rules = OrderRules.fixed(pepeKrw.market.priceTick), marketOrderProtectionBps = 0),
            )
        val registry = MarketRegistry(listOf(btcKrw, fixed))
        val ready = jacksonObjectMapper().writeValueAsString(TradingValueFields.markets(registry))
        assertEquals(registry.all(), MarketConfigurationDocument.parse(ready).all())
    }

    @Test
    fun `고정 호가만 쓰면 시장가 보호가 설정돼도 기존 READY 출력 형식을 유지한다`() {
        val fixed = btc.copy(market = btc.market.copy(marketOrderProtectionBps = 500), quoteAssetScale = 6)
        val legacy = TradingValueFields.markets(MarketFixtures.btcOnly)
        assertEquals(legacy, TradingValueFields.markets(MarketRegistry(listOf(fixed))))
    }

    @Test
    fun `기존 단일 노드의 loopback 연결은 유지한다`() {
        val settings = DevelopmentFundingSettings(Path.of("/tmp/native-funding"), markets = MarketFixtures.btcOnly)
        assertFalse(settings.clustered)
        assertEquals("127.0.0.1:19704", settings.endpoint(4))
        assertEquals("0=127.0.0.1:19700", settings.ingressEndpoints)
        assertFalse(settings.recoverExisting)
    }

    @Test
    fun `기존 기록 복구는 명시한 참 거짓 설정만 허용한다`() {
        assertFalse(developmentClusterSettings(environment()).recoverExisting)
        assertTrue(developmentClusterSettings(environment() + ("FUNDING_RECOVER_EXISTING" to "true")).recoverExisting)
        assertFalse(developmentClusterSettings(environment() + ("FUNDING_RECOVER_EXISTING" to "false")).recoverExisting)
        assertFailsWith<IllegalArgumentException> {
            developmentClusterSettings(environment() + ("FUNDING_RECOVER_EXISTING" to "yes"))
        }
    }

    @Test
    fun `환경 설정은 공통 멤버와 자기 컨테이너의 경로 주소를 구분한다`() {
        val settings = developmentClusterSettings(environment())
        assertTrue(settings.clustered)
        assertEquals(1, settings.memberId)
        assertEquals("node1:19704", settings.endpoint(4))
        assertEquals("0.0.0.0", settings.bindHost)
        assertEquals("0=node0:19700,1=node1:19700,2=node2:19700", settings.ingressEndpoints)
        assertEquals("/records/run1/driver", settings.driverDirectory)
    }

    @Test
    fun `목록에 없는 멤버나 목적지로 쓸 수 없는 주소를 거절한다`() {
        assertFailsWith<IllegalArgumentException> { developmentClusterSettings(environment() + ("FUNDING_MEMBER_ID" to "3")) }
        assertFailsWith<IllegalArgumentException> { developmentClusterSettings(environment() + ("FUNDING_HOST" to "0.0.0.0")) }
        assertFailsWith<IllegalArgumentException> { developmentClusterSettings(environment() - "FUNDING_MEMBERS") }
    }

    @Test
    fun `등록된 마켓은 목록 순서와 관계없이 자기 자산과 정책으로 찾는다`() {
        listOf(listOf(btc, sui), listOf(sui, btc)).forEach { contexts ->
            val markets = MarketRegistry(contexts)
            assertEquals(btc, markets[btc.market.marketId])
            assertEquals(sui, markets[sui.market.marketId])
            assertNull(markets[MarketId("ETH-USDT")])
        }
    }

    @Test
    fun `등록 뒤 원본 목록과 조회값을 바꿔도 등록 설정은 바뀌지 않는다`() {
        val source = mutableListOf(btc, sui)
        val markets = MarketRegistry(source)
        source.clear()
        source += btc.copy(feePolicySnapshot = btc.feePolicySnapshot.copy(scheduleVersion = 3))
        val changed = requireNotNull(markets[sui.market.marketId]).copy(market = btc.market)
        assertEquals(btc.market, changed.market)
        assertEquals(btc, markets[btc.market.marketId])
        assertEquals(sui, markets[sui.market.marketId])
    }

    @Test
    fun `빈 등록과 같은 ID 중복은 같은 내용이어도 거절한다`() {
        assertFailsWith<IllegalArgumentException> { MarketRegistry(emptyList()) }
        assertFailsWith<IllegalArgumentException> { MarketRegistry(listOf(btc, btc)) }
        assertFailsWith<IllegalArgumentException> {
            MarketRegistry(listOf(btc, btc.copy(feePolicySnapshot = sui.feePolicySnapshot)))
        }
    }

    @Test
    fun `단일 마켓의 정의와 수수료는 주입한 등록값에서 파생된다`() {
        val settings = DevelopmentFundingSettings(Path.of("/tmp/single-market"), markets = MarketFixtures.btcOnly)
        assertEquals(btc.market, settings.market)
        assertEquals(btc.feePolicySnapshot, settings.feePolicySnapshot)
        val custom = settings.copy(markets = MarketRegistry(listOf(sui)))
        assertEquals(sui.market, custom.market)
        assertEquals(sui.feePolicySnapshot, custom.feePolicySnapshot)
    }

    @Test
    fun `단일 마켓 전용 접근은 여러 등록 중 첫 항목을 임의로 고르지 않는다`() {
        val settings =
            DevelopmentFundingSettings(Path.of("/tmp/multiple-markets"), markets = MarketRegistry(listOf(btc, sui)))
        assertFailsWith<IllegalArgumentException> { settings.market }
        assertFailsWith<IllegalArgumentException> { settings.feePolicySnapshot }
    }

    @Test
    fun `두 번째 마켓에도 기존 식별자와 현물 정책 제약을 적용한다`() {
        listOf("x".repeat(65), "SUI\u0000", "\uD800").forEach { invalid ->
            listOf(
                sui.market.copy(marketId = MarketId(invalid)),
                sui.market.copy(baseAssetId = AssetId(invalid)),
                sui.market.copy(quoteAssetId = AssetId(invalid)),
            ).forEach { market ->
                assertFailsWith<IllegalArgumentException> {
                    MarketRegistry(listOf(btc, sui.copy(market = market)))
                }
            }
        }
        listOf(
            sui.market.copy(baseAssetId = AssetId("S:UI")),
            sui.market.copy(quoteAssetId = AssetId("US:DT")),
        ).forEach { market ->
            assertFailsWith<IllegalArgumentException> { sui.copy(market = market) }
        }
        assertFailsWith<IllegalArgumentException> {
            sui.copy(feePolicySnapshot = sui.feePolicySnapshot.copy(productType = FeeProductType.PERPETUAL_FUTURES))
        }
    }

    @Test
    fun `전송 한계 안의 64개 유니코드 코드포인트와 스케일 경계를 허용한다`() {
        val identifier = "\uD83D\uDE80".repeat(64)
        listOf(0 to 1L, 18 to 1_000_000_000_000_000_000L).forEach { (scale, step) ->
            val context =
                sui.copy(market = sui.market.copy(marketId = MarketId(identifier), baseAssetScale = scale, quantityStep = step))
            assertEquals(context, MarketRegistry(listOf(context)).single())
        }
    }

    private fun environment() =
        mapOf(
            "FUNDING_BOUNDED_MANIFEST" to writeProbeManifest(directory),
            "FUNDING_RUN_ID" to "run1",
            "FUNDING_RUN_ROOT" to "/records/run1",
            "FUNDING_MEMBERS" to members,
            "FUNDING_MEMBER_ID" to "1",
            "FUNDING_HOST" to "node1",
            "FUNDING_BIND_HOST" to "0.0.0.0",
        )
}
