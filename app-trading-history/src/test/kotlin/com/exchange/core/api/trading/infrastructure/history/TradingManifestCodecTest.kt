package com.exchange.core.api.trading.infrastructure.history

import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderPolicy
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
    fun `기존 세 형식의 고정 바이트를 보존하고 정책을 쓰면 모든 마켓에 4바이트를 더한다`() {
        // 필드 순서와 big-endian 정수 폭으로 독립 계산한 SHA-256이다.
        val hashes =
            listOf(
                "208b148d3c349b32e74e450a607ade35cc9b9ea92dc0bc3f68012ecf7b323c94",
                "bc58c9878bd88550ec40d1d0c57572bb28a6c6519e4da3e5a33090881fccfdb1",
                "bdb695a4154ed360b94a0b145f3339a00fcf29b280669a61739bdf9fb61515f8",
                "7a7965c7c3046a48ac06d5462ea5ce135dba9d2f1a2210c3ea30d02dafbe61ee",
            )
        for (version in 1..4) {
            val manifest = example(version)
            val bytes = codec.encodeManifest(manifest)
            assertEquals(version, ByteBuffer.wrap(bytes).getInt(4))
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            assertEquals(hashes[version - 1], digest.toHexString())
            assertEquals(manifest, codec.decodeManifest(bytes))
        }
        val mixed = codec.encodeManifest(example(4))
        assertEquals(codec.encodeManifest(example(3)).size + 2 * Int.SIZE_BYTES, mixed.size)
        val fields = ByteBuffer.wrap(mixed)
        assertEquals(0, fields.getInt(313))
        assertEquals(1, fields.getInt(414))
        for (code in listOf(-1, 0, 2, Int.MAX_VALUE)) {
            // 마지막 정책을 지운 v4도 고정 마켓의 정규 인코딩인 v3과 다르므로 거절한다.
            fields.putInt(414, code)
            assertFailsWith<IllegalArgumentException> { codec.decodeManifest(mixed) }
        }
    }

    @Test
    fun `원화 정책을 포함한 3072바이트 경계를 코덱과 자금 및 매칭 역할이 똑같이 판정한다`() {
        val markets =
            List(25) { index ->
                val base = "M" + index.toString().padStart(2, '0')
                val market = MarketDefinition(MarketId("$base-KRW"), AssetId(base), krw, 0, 1, 1, 100, OrderPolicy.KRW_V1)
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

        // 248바이트 헤더, 25개 마켓 각 99바이트, 구성·자산 306바이트를 뺀 43바이트가 알고리즘 ID 한도다.
        val exact = topology(43)
        val bytes = codec.encodeManifest(exact.fundsManifest)
        assertEquals(BoundedTradingStateCodec.MAX_MANIFEST_BYTES, bytes.size)
        assertEquals(exact.fundsManifest, codec.decodeManifest(bytes))
        FundsDispatchConfiguration(exact, inputContractVersion = 2)
        MatchingIntakeConfiguration(exact, declaration, inputContractVersion = 2)

        val excessive = topology(44)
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
                orderPolicy = if (version >= 4) OrderPolicy.KRW_V1 else null,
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
