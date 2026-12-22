package com.exchange.core.market

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class MarketCatalogTest {
    private val btc = AssetId("BTC")
    private val sui = AssetId("SUI")
    private val usdt = AssetId("USDT")
    private val krw = AssetId("KRW")

    @Test
    fun `같은 자산을 여러 거래쌍에 써도 마켓은 독립적이고 자산별 자릿수는 하나다`() {
        val suiBtc = listing("SUI-BTC", sui, btc, 9, 8)
        val suiKrw = listing("SUI-KRW", sui, krw, 9, 0)
        val suiUsdt = listing("SUI-USDT", sui, usdt, 9, 6)
        val btcUsdt = listing("BTC-USDT", btc, usdt, 8, 6)
        val input = mutableListOf(suiUsdt, suiKrw, btcUsdt, suiBtc)
        val catalog = MarketCatalog(input)
        input.clear()

        assertEquals(listOf(btcUsdt, suiBtc, suiKrw, suiUsdt), catalog.markets)
        assertSame(suiBtc, catalog[MarketId("SUI-BTC")])
        assertNull(catalog[MarketId("BTC-KRW")])
        assertEquals(mapOf(sui to 9, btc to 8, usdt to 6, krw to 0), catalog.assetScales)
        assertFailsWith<IllegalArgumentException> { catalog.single() }
        assertFailsWith<UnsupportedOperationException> { (catalog.markets as MutableList).clear() }
    }

    @Test
    fun `기준 자산과 호가 자산이 서로 다른 마켓에 등장할 때도 자릿수 충돌을 거절한다`() {
        val btcUsdt = listing("BTC-USDT", btc, usdt, 8, 6)
        val wrong = listing("SUI-BTC", sui, btc, 9, 7)
        assertFailsWith<IllegalArgumentException> { MarketCatalog(listOf(btcUsdt, wrong)) }
        assertFailsWith<IllegalArgumentException> { MarketCatalog(listOf(wrong, btcUsdt)) }
        assertFailsWith<IllegalArgumentException> { MarketCatalog(listOf(listing("SUI-BTC", sui, btc, 9, 19))) }
    }

    @Test
    fun `빈 목록과 중복 ID와 다른 ID로 등록한 같은 거래쌍을 구별한다`() {
        val first = listing("SUI-KRW", sui, krw, 9, 0)
        val sameId = listing("SUI-KRW", sui, usdt, 9, 6)
        val samePair = listing("DIFFERENT", sui, krw, 9, 0)
        assertFailsWith<IllegalArgumentException> { MarketCatalog(emptyList<ListedMarket>()) }
        assertFailsWith<IllegalArgumentException> { MarketCatalog(listOf(first, sameId)) }
        assertFailsWith<IllegalArgumentException> { MarketCatalog(listOf(first, samePair)) }
    }

    @Test
    fun `이전 단일 마켓 설정에 없던 호가 자릿수는 추측하지 않는다`() {
        val first = listing("BTC-USDT", btc, usdt, 8, null)
        val catalog = MarketCatalog(listOf(first))
        assertSame(first, catalog.single())
        assertEquals(mapOf(btc to 8), catalog.assetScales)
    }

    private fun listing(
        id: String,
        base: AssetId,
        quote: AssetId,
        baseScale: Int,
        quoteScale: Int?,
    ): ListedMarket =
        object : ListedMarket {
            override val market = MarketDefinition(MarketId(id), base, quote, baseScale)
            override val quoteAssetScale = quoteScale
        }
}
