package com.exchange.core.api.marketdata.application

import com.exchange.core.api.trading.application.port.MarketCatalogPublicationGuard
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VerifiedMarketCatalogSourceTest {
    private val quote = AssetId("USDT")
    private val fees = TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO))
    private val active = manifest(mapOf(quote to 6))

    @Test
    fun `검증한 설정 버전이 바뀌면 이미 읽은 목록도 발행하지 않는다`() {
        var version: Long? = null
        var publications = 0
        val source =
            VerifiedMarketCatalogSource("funds", active, null, emptyMap(), { version }) { identity, markets, scales, publish ->
                assertEquals("funds", identity)
                assertEquals(setOf("SUI-USDT", "BTC-USDT"), markets)
                assertEquals(mapOf("BTC" to 8, "SUI" to 9, "USDT" to 6), scales)
                publish()
            }
        assertTrue(source.enabled)
        assertNull(source.read())
        version = 1
        val catalog = assertNotNull(source.read())
        assertEquals(listOf("BTC-USDT", "SUI-USDT"), catalog.markets.map { it.marketId })
        source.publishIfCurrent(catalog) { publications++ }
        version = 2
        source.publishIfCurrent(catalog) { publications++ }
        assertNull(source.read())
        assertEquals(1, publications)
    }

    @Test
    fun `발행 직전 저장소가 현재 원본을 인정하지 않으면 전달하지 않는다`() {
        var checked = false
        val source =
            VerifiedMarketCatalogSource("funds", active, null, emptyMap(), { 1 }) { _, _, _, _ ->
                checked = true
            }
        source.publishIfCurrent(assertNotNull(source.read())) { error("이전 목록 발행") }
        assertTrue(checked)
    }

    @Test
    fun `기존 마켓의 호가 자산 자릿수가 없으면 임의로 추정하지 않는다`() {
        val legacy = manifest(emptyMap())
        val unused = MarketCatalogPublicationGuard { _, _, _, _ -> error("목록 발행 시도") }
        val unknown = VerifiedMarketCatalogSource("funds", legacy, null, emptyMap(), { 1 }, unused)
        assertFalse(unknown.enabled)
        assertNull(unknown.read())
        assertFailsWith<IllegalArgumentException> {
            VerifiedMarketCatalogSource("funds", active, legacy, emptyMap(), { 1 }, unused)
        }
        assertFailsWith<IllegalArgumentException> {
            VerifiedMarketCatalogSource("funds", active, legacy, mapOf(quote to 5), { 1 }, unused)
        }
        assertFailsWith<IllegalArgumentException> {
            VerifiedMarketCatalogSource("funds", active, null, mapOf(AssetId("ETH") to 8), { 1 }, unused)
        }
        val source = VerifiedMarketCatalogSource("funds", legacy, legacy, mapOf(quote to 6), { 1 }, unused)
        assertTrue(assertNotNull(source.read()).markets.all { it.quoteAssetScale == 6 })
    }

    private fun manifest(scales: Map<AssetId, Int>) =
        TradingClusterManifest(
            ClusterLineage(17, 1),
            "catalog",
            "a".repeat(64),
            "b".repeat(64),
            1,
            listOf(
                TradingMarketContext(MarketDefinition(MarketId("SUI-USDT"), AssetId("SUI"), quote, 9), fees, 0),
                TradingMarketContext(MarketDefinition(MarketId("BTC-USDT"), AssetId("BTC"), quote, 8), fees, 1),
            ),
            TradingResourceLimits(),
            configuredAssetScales = scales,
        )
}
