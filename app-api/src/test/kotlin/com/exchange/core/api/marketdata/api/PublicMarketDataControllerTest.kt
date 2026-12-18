package com.exchange.core.api.marketdata.api

import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.market.fixture.MarketFixtures
import com.exchange.core.api.market.infrastructure.configuration.MarketConfigurationDocument
import com.exchange.core.api.marketdata.application.PublicMarketDataUseCase
import com.exchange.core.api.marketdata.application.VerifiedMarketCatalogSource
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.module.kotlin.jacksonObjectMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PublicMarketDataControllerTest {
    @Test
    fun `공개 목록은 각 마켓의 실제 호가 구간과 금액을 정수 문자열로 내려주고 고정 호가는 생략한다`() {
        val krw = MarketConfigurationDocument.parse(MarketFixtures.krwDocument)
        val registry = MarketRegistry(krw.all() + MarketFixtures.btcUsdt.copy(quoteAssetScale = 6))
        val manifest =
            TradingClusterManifest(
                ClusterLineage(17, 1),
                "public-markets",
                "a".repeat(64),
                "b".repeat(64),
                1,
                registry.all().mapIndexed { index, context -> TradingMarketContext(context.market, context.feePolicySnapshot, index) },
                TradingResourceLimits(),
                configuredAssetScales = registry.assetScales,
            )
        val source = VerifiedMarketCatalogSource("funds", manifest, null, emptyMap(), { 1 }) { _, _, _, _ -> }
        val useCase = mock(PublicMarketDataUseCase::class.java)
        doReturn(PublicMarketCatalogRead.Ready(assertNotNull(source.read()))).`when`(useCase).catalog()
        val http = MockMvcBuilders.standaloneSetup(PublicMarketDataController(useCase)).build()
        val response =
            http
                .perform(get("/api/trading/v3/markets"))
                .andExpect(status().isOk)
                .andReturn()
                .response
        val json = jacksonObjectMapper()
        val policyRepresentation = "application/vnd.exchange.trading-policy.v1+json"
        val optedIn =
            http
                .perform(get("/api/trading/v3/markets").accept(policyRepresentation))
                .andExpect(status().isOk)
                .andReturn()
                .response
        assertEquals(policyRepresentation, optedIn.contentType)
        assertEquals(json.readTree(response.contentAsByteArray), json.readTree(optedIn.contentAsByteArray))
        val markets = json.readTree(response.contentAsByteArray).path("markets").associateBy { it.path("marketId").asString() }
        assertEquals(setOf("BTC-KRW", "BTC-USDT", "PEPE-KRW"), markets.keys)
        assertFalse(markets.getValue("BTC-USDT").has("orderPolicy"))
        for (marketId in listOf("BTC-KRW", "PEPE-KRW")) {
            val market = markets.getValue(marketId)
            assertEquals(8, market.path("quoteAssetScale").intValue())
            assertTrue(market.path("marketOrderEnabled").booleanValue())
            assertEquals("1", market.path("quantityStep").stringValue())
            val policy = market.path("orderPolicy")
            assertEquals("KRW_V1", policy.path("id").stringValue())
            assertEquals("500000000000", policy.path("minimumAmount").stringValue())
            assertEquals("100000000000000000", policy.path("maximumAmount").stringValue())
            val bands = policy.path("priceBands")
            assertTrue(bands.all { it.path("fromInclusive").isString && it.path("tick").isString })
            assertEquals(market.path("priceTick"), bands.first().path("tick"))
            assertEquals(json.readTree("""{"fromInclusive":"100000000000000","tick":"100000000000"}"""), bands.last())
        }
        val btc = markets.getValue("BTC-KRW")
        val pepe = markets.getValue("PEPE-KRW")
        val contract = requireNotNull(javaClass.getResource("/krw-v1.json")).readText()
        assertEquals(json.readTree(contract), pepe.path("orderPolicy"))
        assertEquals(8, btc.path("baseAssetScale").intValue())
        assertEquals(0, pepe.path("baseAssetScale").intValue())
        val btcBands = btc.at("/orderPolicy/priceBands")
        val pepeBands = pepe.at("/orderPolicy/priceBands")
        assertEquals(7, btcBands.size())
        assertEquals(15, pepeBands.size())
        assertEquals(json.readTree("""{"fromInclusive":"10000000000","tick":"100000000"}"""), btcBands.first())
        assertEquals(json.readTree("""{"fromInclusive":"1","tick":"1"}"""), pepeBands.first())
        assertEquals(btcBands.toList(), pepeBands.drop(8))
    }
}
