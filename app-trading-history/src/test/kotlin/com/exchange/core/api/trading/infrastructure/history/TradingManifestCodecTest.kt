package com.exchange.core.api.trading.infrastructure.history

import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TradingManifestCodecTest {
    private val codec = BoundedTradingStateCodec()
    private val funds = ClusterLineage(1, 2)
    private val matching = ClusterLineage(3, 4)
    private val krw = AssetId("KRW")
    private val fees = TradingHistoryFixture().policy

    @Test
    fun `구간 호가와 고정 호가를 복원하고 잘못된 길이나 지원하지 않는 버전을 거부한다`() {
        val previous = example(3)
        val btc = previous.markets.first()
        val table = listOf(PriceTickBand(100_000_000, 100_000_000))
        val initial = OrderRules.initial(krw, 8, table, 500, 1_000)
        val manifest =
            TradingClusterManifest(
                funds,
                previous.algorithmId,
                previous.executionArtifactSha256,
                previous.schemaSha256,
                2,
                listOf(btc.copy(market = btc.market.copy(rules = initial)), previous.markets.last()),
                previous.limits,
                previous.configurationMarkets,
                previous.configuredAssetScales,
            )
        val bytes = codec.encodeManifest(manifest)
        val fields = ByteBuffer.wrap(bytes)
        val size = PolicyCodec.encodeInitialRules(initial).size
        assertEquals(5, fields.getInt(4))
        assertEquals(size, fields.getInt(313))
        assertEquals(0, fields.getInt(414 + size))
        assertEquals(codec.encodeManifest(previous).size + size + 2 * Int.SIZE_BYTES, bytes.size)
        assertEquals(manifest, codec.decodeManifest(bytes))
        for ((offset, value) in listOf(4 to 4, 313 to Int.MAX_VALUE, 313 to (size - 1), 414 + size to -2)) {
            val damaged = ByteBuffer.wrap(bytes.copyOf()).putInt(offset, value).array()
            assertFailsWith<IllegalArgumentException> { codec.decodeManifest(damaged) }
        }
    }

    @Test
    fun `고정 호가 마켓의 세 가지 매니페스트 형식은 바이트 단위로 보존한다`() {
        val hashes =
            listOf(
                "208b148d3c349b32e74e450a607ade35cc9b9ea92dc0bc3f68012ecf7b323c94",
                "bc58c9878bd88550ec40d1d0c57572bb28a6c6519e4da3e5a33090881fccfdb1",
                "bdb695a4154ed360b94a0b145f3339a00fcf29b280669a61739bdf9fb61515f8",
            )
        for (version in 1..3) {
            val manifest = example(version)
            val bytes = codec.encodeManifest(manifest)
            assertEquals(version, ByteBuffer.wrap(bytes).getInt(4))
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            assertEquals(hashes[version - 1], digest.toHexString())
            assertEquals(manifest, codec.decodeManifest(bytes))
        }
    }

    @Test
    fun `원화 정책을 포함한 3072바이트 경계를 코덱과 자금 및 매칭 역할이 똑같이 판정한다`() {
        val rules = OrderRules.initial(krw, 8, listOf(PriceTickBand(1, 1)), 1, 1_000_000)
        val markets =
            List(24) { index ->
                val base = "M" + index.toString().padStart(2, '0')
                val market =
                    MarketDefinition(
                        MarketId("$base-KRW"),
                        AssetId(base),
                        krw,
                        0,
                        1,
                        1,
                        100,
                        if (index ==
                            0
                        ) {
                            rules
                        } else {
                            OrderRules.fixed(1)
                        },
                    )
                TradingMarketContext(market, fees, index)
            }
        val declaration =
            TradingRoleDeclaration(TradingServiceRole.MATCHING, matching, 1, markets, markets.associate { it.market.marketId to 1L })

        fun topology(algorithmBytes: Int): TradingRoleTopology {
            val manifest =
                TradingClusterManifest(
                    funds,
                    "x".repeat(algorithmBytes),
                    "a".repeat(64),
                    "b".repeat(64),
                    1,
                    markets,
                    TradingResourceLimits(maxMarkets = 25, maxAssets = 26, maxInboxBytes = 1_048_576),
                    configuredAssetScales = mapOf(krw to 8),
                )
            return TradingRoleTopology(manifest, markets.map { TradingMarketAssignment(it.market.marketId, matching, 1) })
        }

        val boundary = BoundedTradingStateCodec.MAX_MANIFEST_BYTES - codec.encodeManifest(topology(1).fundsManifest).size + 1
        val exact = topology(boundary)
        val bytes = codec.encodeManifest(exact.fundsManifest)
        assertEquals(BoundedTradingStateCodec.MAX_MANIFEST_BYTES, bytes.size)
        assertEquals(exact.fundsManifest, codec.decodeManifest(bytes))
        FundsDispatchConfiguration(exact, inputContractVersion = 2)
        MatchingIntakeConfiguration(exact, declaration, inputContractVersion = 2)

        val excessive = topology(boundary + 1)
        assertFailsWith<IllegalArgumentException> { codec.encodeManifest(excessive.fundsManifest) }
        assertFailsWith<IllegalArgumentException> { FundsDispatchConfiguration(excessive, inputContractVersion = 2) }
        assertFailsWith<IllegalArgumentException> { MatchingIntakeConfiguration(excessive, declaration, inputContractVersion = 2) }
    }

    private fun example(version: Int): TradingClusterManifest {
        val btc = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), krw, 8, 100_000_000, 1)
        val pepe =
            MarketDefinition(
                MarketId("PEPE-KRW"),
                AssetId("PEPE"),
                krw,
                0,
                marketOrderProtectionBps = if (version >= 2) 100 else null,
            )
        val all = setOf(btc.marketId, pepe.marketId)
        return TradingClusterManifest(
            funds,
            "order-policy",
            "a".repeat(64),
            "b".repeat(64),
            2,
            listOf(TradingMarketContext(btc, fees, 0), TradingMarketContext(pepe, fees, 1)),
            TradingResourceLimits(),
            if (version >= 3) mapOf(1L to setOf(btc.marketId), 2L to all) else mapOf(2L to all),
            if (version >= 3) mapOf(krw to 8) else emptyMap(),
        )
    }
}
