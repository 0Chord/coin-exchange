package com.exchange.core.api.trading.infrastructure.history.snapshot

import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec.Companion.MAX_MANIFEST_BYTES
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

internal object TradingManifestCodec {
    private const val MANIFEST_MAGIC = 0x424d414e
    private const val RULES_VERSION = 5

    fun encode(manifest: TradingClusterManifest): ByteArray =
        ByteArrayOutputStream().use { bytes ->
            SnapshotOutput(bytes).use { writeManifest(it, manifest) }
            bytes.toByteArray().also { require(it.size <= MAX_MANIFEST_BYTES) }
        }

    fun decode(bytes: ByteArray): TradingClusterManifest {
        require(bytes.size in 1..MAX_MANIFEST_BYTES)
        return SnapshotInput(ByteArrayInputStream(bytes), "bounded").use { input ->
            val manifest = readManifest(input)
            require(input.read() == -1)
            require(encode(manifest).contentEquals(bytes)) { "noncanonical manifest" }
            manifest
        }
    }

    private fun writeManifest(
        out: SnapshotOutput,
        m: TradingClusterManifest,
    ) {
        out.writeInt(MANIFEST_MAGIC)
        val manifestVersion =
            when {
                m.markets.any { it.market.rules.isConfigured } -> RULES_VERSION
                m.configurationMarkets.size > 1 || m.configuredAssetScales.isNotEmpty() -> 3
                m.markets.any { it.market.marketOrderProtectionBps != null } -> 2
                else -> 1
            }
        out.writeInt(manifestVersion)
        out.writeLong(m.lineage.high)
        out.writeLong(m.lineage.low)
        out.text(m.algorithmId)
        out.text(m.executionArtifactSha256)
        out.text(m.schemaSha256)
        out.writeLong(m.configurationVersion)
        val l = m.limits
        listOf(l.maxAccounts, l.channelsPerAccount, l.maxChannels, l.requestWindow, l.maxInboxEntries).forEach(out::writeInt)
        out.writeLong(l.maxInboxBytes)
        listOf(
            l.maxActiveOrders,
            l.maxPendingOrders,
            l.maxMarketActiveOrders,
            l.maxMarketPendingOrders,
            l.maxBalanceKeys,
            l.maxPreparations,
        ).forEach(out::writeInt)
        out.writeLong(l.maxPreparationBytes)
        out.writeInt(l.maxMarkets)
        out.writeInt(l.maxAssets)
        out.writeInt(l.maxIdentifierBytes)
        out.rows(m.markets) { c ->
            out.writeInt(c.ordinal)
            val d = c.market
            require(
                c.stamp == null && !d.rules.isPublished && d.entryStep == d.quantityStep && c.feePolicySnapshot.feeTier in FeeTier.entries,
            ) {
                "dynamic terms cannot be stored in the execution manifest"
            }
            out.text(d.marketId.value)
            out.text(d.baseAssetId.value)
            out.text(d.quoteAssetId.value)
            out.writeInt(d.baseAssetScale)
            out.writeLong(d.priceTick)
            out.writeLong(d.quantityStep)
            if (manifestVersion >= 2) out.writeInt(d.marketOrderProtectionBps ?: -1)
            if (d.rules.isConfigured) {
                out.blob(PolicyCodec.encodeInitialRules(d.rules), PolicyCodec.MAX_INITIAL_RULE_BYTES)
            } else if (manifestVersion == RULES_VERSION) {
                out.writeInt(0)
            }
            val p = c.feePolicySnapshot
            out.text(p.productType.name)
            out.text(p.feeTier.name)
            out.writeLong(p.scheduleVersion)
            out.writeLong(p.feeRates.makerFeeRate.partsPerMillion)
            out.writeLong(p.feeRates.takerFeeRate.partsPerMillion)
        }
        if (manifestVersion >= 3) {
            out.rows(m.configurationMarkets.entries.toList()) { (version, markets) ->
                out.writeLong(version)
                out.rows(markets.sortedBy(MarketId::value)) { out.text(it.value) }
            }
            out.rows(m.configuredAssetScales.entries.sortedBy { it.key.value }) { (asset, scale) ->
                out.text(asset.value)
                out.writeInt(scale)
            }
        }
    }

    private fun readManifest(input: SnapshotInput): TradingClusterManifest {
        require(input.readInt() == MANIFEST_MAGIC)
        val manifestVersion = input.readInt()
        require(manifestVersion in 1..3 || manifestVersion == RULES_VERSION) { "unsupported market manifest" }
        val lineage = ClusterLineage(high = input.readLong(), low = input.readLong())
        val algorithm = input.text()
        val artifact = input.text()
        val schema = input.text()
        val version = input.readLong()
        val limits =
            TradingResourceLimits(
                maxAccounts = input.readInt(),
                channelsPerAccount = input.readInt(),
                maxChannels = input.readInt(),
                requestWindow = input.readInt(),
                maxInboxEntries = input.readInt(),
                maxInboxBytes = input.readLong(),
                maxActiveOrders = input.readInt(),
                maxPendingOrders = input.readInt(),
                maxMarketActiveOrders = input.readInt(),
                maxMarketPendingOrders = input.readInt(),
                maxBalanceKeys = input.readInt(),
                maxPreparations = input.readInt(),
                maxPreparationBytes = input.readLong(),
                maxMarkets = input.readInt(),
                maxAssets = input.readInt(),
                maxIdentifierBytes = input.readInt(),
            )
        val markets =
            input.rows(minOf(limits.maxMarkets, 128)) {
                val ordinal = input.readInt()
                val id = MarketId(input.text())
                val base = AssetId(input.text())
                val quote = AssetId(input.text())
                val scale = input.readInt()
                val tick = input.readLong()
                val step = input.readLong()
                val protection = if (manifestVersion >= 2) input.readInt().also { require(it >= -1) }.takeIf { it >= 0 } else null
                val market = MarketDefinition(id, base, quote, scale, tick, step, protection, readRules(input, manifestVersion, tick))
                val policy =
                    TradingFeePolicySnapshot(
                        FeeProductType.valueOf(input.text()),
                        FeeTier.valueOf(input.text()),
                        input.readLong(),
                        MakerTakerFeeRates(FeeRate(input.readLong()), FeeRate(input.readLong())),
                    )
                TradingMarketContext(market, policy, ordinal)
            }
        if (manifestVersion < 3) return TradingClusterManifest(lineage, algorithm, artifact, schema, version, markets, limits)
        val historyRows =
            input.rows(markets.size) {
                val configured = input.readLong()
                val ids = input.rows(markets.size) { MarketId(input.text()) }.toSet()
                configured to ids
            }
        val assets = input.rows(limits.maxAssets) { AssetId(input.text()) to input.readInt() }
        return TradingClusterManifest(lineage, algorithm, artifact, schema, version, markets, limits, historyRows.toMap(), assets.toMap())
    }

    /** 같은 구성에 고정 호가와 구간 호가가 함께 있을 수 있다. 길이 0은 고정 호가를 뜻한다. */
    private fun readRules(
        input: SnapshotInput,
        version: Int,
        tick: Long,
    ): OrderRules {
        if (version != RULES_VERSION) return OrderRules.fixed(tick)
        val size = input.readInt()
        if (size == 0) return OrderRules.fixed(tick)
        require(size in 1..PolicyCodec.MAX_INITIAL_RULE_BYTES)
        return PolicyCodec.decodeInitialRules(ByteArray(size).also(input::readFully))
    }
}
