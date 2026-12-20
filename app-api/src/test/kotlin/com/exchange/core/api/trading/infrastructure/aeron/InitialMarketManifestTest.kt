package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.fixture.MarketFixtures
import com.exchange.core.api.market.infrastructure.configuration.InitialTradingPolicyLoader
import com.exchange.core.api.market.infrastructure.configuration.MarketSettingsLoader
import com.exchange.core.api.market.infrastructure.persistence.MarketConfigurationDatabaseSettings
import com.exchange.core.api.market.infrastructure.persistence.PostgresMarketConfigurationStore
import com.exchange.core.api.trading.infrastructure.aeron.market.initialMarketManifest
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingRoleTopology
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InitialMarketManifestTest {
    @TempDir
    lateinit var directory: Path
    private val codec = BoundedTradingStateCodec()

    @Test
    fun `최초 구성은 지정한 DB 버전과 지문에 묶이며 같은 경로에 다른 정책을 쓰지 못한다`() {
        MarketConfigurationDatabase().use { database ->
            val document = MarketFixtures.krwRulesDocument
            val settings = MarketConfigurationDatabaseSettings.from(database.environment(1, ""))
            val store = PostgresMarketConfigurationStore(settings)
            val registration = store.register(7, document.encodeToByteArray())
            val env = database.environment(7, document)
            assertEquals(registration.sha256, env.getValue("FUNDING_MARKET_CONFIG_SHA256"))
            val path = directory.resolve("initial.bin")
            val args = arrayOf("--initial", path.toString(), "1", "2", "spot")
            writeMarketManifest(args, env)
            val bytes = Files.readAllBytes(path)
            val manifest = codec.decodeManifest(bytes)
            assertEquals(7L, manifest.configurationVersion)
            assertTrue(manifest.markets.all { it.market.rules.isConfigured })
            assertEquals(listOf(7, 15), manifest.markets.map { it.market.priceBands().size })

            val changed = document.replace("\"minimumAmount\": 500000000000", "\"minimumAmount\": 700000000000")
            store.register(8, changed.encodeToByteArray())
            writeMarketManifest(args, env)
            assertFailsWith<IllegalArgumentException> { writeMarketManifest(args, database.environment(7, changed)) }
            assertFailsWith<IllegalArgumentException> { writeMarketManifest(args, database.environment(8, changed)) }
            assertContentEquals(bytes, Files.readAllBytes(path))
            val loader = InitialTradingPolicyLoader(store)
            val original = topology(manifest)
            val expected = PolicyTopology.seed(manifest, original.assignments)
            assertContentEquals(PolicyCodec.encodeRelease(expected), PolicyCodec.encodeRelease(loader.load(original)))
            val other = manifest.markets.map { it.copy(market = it.market.copy(marketOrderProtectionBps = 77)) }

            fun modified(version: Long) =
                TradingClusterManifest(
                    manifest.lineage,
                    manifest.algorithmId,
                    manifest.executionArtifactSha256,
                    manifest.schemaSha256,
                    version,
                    other,
                    manifest.limits,
                    configuredAssetScales = manifest.configuredAssetScales,
                )
            assertFailsWith<IllegalArgumentException> { loader.load(topology(modified(7))) }
            assertFailsWith<IllegalArgumentException> { loader.load(topology(modified(9))) }
        }
    }

    @Test
    fun `새 마켓 추가 시 기존 마켓의 순서와 호가표 및 한도를 보존한다`() {
        MarketConfigurationDatabase().use { database ->
            val before = directory.resolve("previous.bin")
            val previous = database.register(MarketFixtures.krwRulesDocument)
            writeMarketManifest(arrayOf("--initial", before.toString(), "1", "2", "spot"), previous)
            val original = codec.decodeManifest(Files.readAllBytes(before))
            val expanded = directory.resolve("expanded.bin")
            val args = arrayOf(before.toString(), expanded.toString())
            val document =
                MarketFixtures.krwRulesDocument.trim().dropLast(1) + """,
                {"marketId":"SUI-KRW","baseAssetId":"SUI","quoteAssetId":"KRW","baseQuantityScale":0,"quoteAssetScale":8,
                 "priceTick":1,"quantityStep":1,"orderRules":{"minimumAmount":3,"maximumAmount":3,"bands":[{"fromInclusive":2,"tick":1}]},
                 "feePolicy":{"productType":"SPOT","feeTier":"NORMAL","scheduleVersion":1,"makerPartsPerMillion":0,"takerPartsPerMillion":0}}]
            """
            val settings = MarketConfigurationDatabaseSettings.from(previous)
            val store = PostgresMarketConfigurationStore(settings)
            store.register(2, document.encodeToByteArray())
            writeMarketManifest(args, database.environment(2, document))
            val current = codec.decodeManifest(Files.readAllBytes(expanded))
            original.requireAppendOnlySuccessor(current)
            assertEquals(original.markets, current.markets.take(original.markets.size))
            assertTrue(
                current.markets
                    .last()
                    .market.rules.isConfigured,
            )
            val topology = topology(current)
            val policy = InitialTradingPolicyLoader(store).load(topology)
            assertEquals(3, policy.markets.size)
            assertContentEquals(
                PolicyCodec.encodeRelease(PolicyTopology.seed(current, topology.assignments)),
                PolicyCodec.encodeRelease(policy),
            )
            val changed = document.replace("\"minimumAmount\": 500000000000", "\"minimumAmount\": 700000000000")
            store.register(3, changed.encodeToByteArray())
            val other = arrayOf(before.toString(), directory.resolve("other.bin").toString())
            assertFailsWith<IllegalArgumentException> { writeMarketManifest(other, database.environment(3, changed)) }
        }
    }

    @Test
    fun `고정 호가 마켓도 같은 버전의 DB 원문이 없거나 다르면 최초 정책을 만들지 않는다`() {
        MarketConfigurationDatabase().use { database ->
            val document = MarketFixtures.BTC_DOCUMENT.replace("\"feePolicy\":", "\"quoteAssetScale\":6,\"feePolicy\":")
            val env = database.register(document)
            val registry = MarketSettingsLoader.load(env)
            val store = PostgresMarketConfigurationStore(MarketConfigurationDatabaseSettings.from(env))
            val loader = InitialTradingPolicyLoader(store)
            val manifest = initialMarketManifest(registry, ClusterLineage(1, 2), "spot")
            val original = topology(manifest)
            assertTrue(
                manifest.markets
                    .single()
                    .market.rules.isFixed,
            )
            assertEquals(PolicyTopology.seed(manifest, original.assignments), loader.load(original))

            val different =
                TradingClusterManifest(
                    manifest.lineage,
                    manifest.algorithmId,
                    manifest.executionArtifactSha256,
                    manifest.schemaSha256,
                    manifest.configurationVersion + 1,
                    manifest.markets,
                    manifest.limits,
                    configuredAssetScales = manifest.assetScales,
                )
            val next = topology(different)
            assertFailsWith<IllegalArgumentException> { loader.load(next) }
            database.register(document.replace("\"scheduleVersion\":1", "\"scheduleVersion\":2"))
            assertFailsWith<IllegalArgumentException> { loader.load(next) }
        }
    }

    private fun topology(manifest: TradingClusterManifest) =
        TradingRoleTopology(
            manifest,
            manifest.markets.map { TradingMarketAssignment(it.market.marketId, ClusterLineage(3, 4), 1) },
        )
}
