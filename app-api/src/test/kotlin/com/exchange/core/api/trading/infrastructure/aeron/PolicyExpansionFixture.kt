package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.configuration.PolicyExpansion
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.trading.policy.PolicyAsset
import com.exchange.core.trading.policy.PolicyAssignment
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyMarketStatus
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.Base64

internal class PolicyExpansionFixture(
    directory: Path,
    extraPortOffsets: List<Int> = emptyList(),
) {
    val settings = SplitTradingHttpTestSettings(directory, ClusterLineage(41, 42))
    private val port = settings.availablePorts(extraPortOffsets)
    private val key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val privateKey: String = Base64.getEncoder().encodeToString(key.private.encoded)
    val publicKey: String = Base64.getEncoder().encodeToString(key.public.encoded)
    val path = directory.resolve("genesis.bin")
    private val template = settings.manifest(MakerTakerFeeRates(FeeRate(1000), FeeRate(1000)), 8)
    private val manifest =
        TradingClusterManifest(
            template.lineage,
            template.algorithmId,
            template.executionArtifactSha256,
            template.schemaSha256,
            1,
            template.markets,
            template.limits.copy(maxMarkets = 3, maxAssets = 4),
            configuredAssetScales = mapOf(AssetId("USDT") to 0),
        )

    init {
        Files.write(path, BoundedTradingStateCodec().encodeManifest(manifest))
    }

    fun environment(role: TradingServiceRole) =
        settings.settingsEnvironment(path, role, port, archiveQuery = true) + ("TRADING_POLICY_PUBLIC_KEY" to publicKey)

    fun node(role: TradingServiceRole) = SplitClusterSettings(environment(role)).node()

    val original = node(TradingServiceRole.FUNDS).configuration
    val lineage = PolicyTopology.lineage(manifest.lineage)
    val seed = PolicyTopology.seed(manifest, original.topology.assignments)
    val first = TradingPolicyChange(lineage, 1, "p1", "", 1, 0, PolicyValidation.revise(seed, seed.copy(version = 1)))
    val added = PolicyAssignment(MarketId("SUI-USDT"), 1, PolicyTopology.lineage(original.matchingLineage), 1)
    val second =
        run {
            val one = requireNotNull(first.release)
            val market =
                one.markets.single().copy(
                    marketId = added.marketId,
                    baseAssetId = AssetId("SUI"),
                    status = PolicyMarketStatus.PREPARING,
                    scheduleId = "sui",
                )
            val release =
                one.copy(
                    parentVersion = 1,
                    version = 2,
                    configurationVersion = 2,
                    assets = one.assets + PolicyAsset(market.baseAssetId, 0, "Sui", true),
                    markets = one.markets + market,
                )
            val hash = PolicyExpansion.configurationHash(original, release, listOf(added))
            TradingPolicyChange(
                lineage,
                2,
                "add-sui",
                PolicyCodec.hash(PolicyCodec.encodeChange(first)),
                1,
                1,
                PolicyValidation.revise(one, release.copy(configurationHash = hash)),
                addedMarkets = listOf(added),
            )
        }
    val third =
        run {
            val two = requireNotNull(second.release)
            val release = two.copy(parentVersion = 2, version = 3, markets = two.markets.map { it.copy(status = PolicyMarketStatus.OPEN) })
            TradingPolicyChange(
                lineage,
                3,
                "open-sui",
                PolicyCodec.hash(PolicyCodec.encodeChange(second)),
                2,
                2,
                PolicyValidation.revise(two, release),
            )
        }
}
