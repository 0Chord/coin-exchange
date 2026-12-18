package com.exchange.core.trading.policy

import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.market.PriceTickBand
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Arrays
import java.util.HexFormat

internal class PolicyWriter(
    private val output: ByteArrayOutputStream = ByteArrayOutputStream(512),
) {
    private val data = DataOutputStream(output)
    private val utf8 = Comparator<String> { left, right -> Arrays.compareUnsigned(left.encodeToByteArray(), right.encodeToByteArray()) }

    fun bytes(): ByteArray = output.toByteArray()

    fun int(value: Int) = data.writeInt(value)

    fun long(value: Long) = data.writeLong(value)

    fun bool(value: Boolean) = data.writeBoolean(value)

    fun text(value: String) = block(value.encodeToByteArray(throwOnInvalidSequence = true))

    fun digest(value: String) {
        require(value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' })
        data.write(HexFormat.of().parseHex(value))
    }

    fun block(value: ByteArray) {
        int(value.size)
        data.write(value)
    }

    private fun <T : Any> optional(
        value: T?,
        write: (T) -> Unit,
    ) {
        bool(value != null)
        if (value != null) write(value)
    }

    private fun <T> collection(
        values: Collection<T>,
        write: (T) -> Unit,
    ) {
        int(values.size)
        values.forEach(write)
    }

    private fun <T> ordered(
        values: Collection<T>,
        key: (T) -> String,
        write: (T) -> Unit,
    ) {
        require(values.distinctBy(key).size == values.size) { "duplicate policy key" }
        collection(values.sortedWith(compareBy(utf8, key)), write)
    }

    fun change(change: TradingPolicyChange) {
        text(change.lineage)
        long(change.changeSeq)
        text(change.changeId)
        text(change.previousHash)
        long(change.expectedConfigurationVersion)
        long(change.expectedPolicyVersion)
        optional(change.release, ::release)
        ordered(change.members, { it.userId.value }) {
            text(it.userId.value)
            long(it.expectedRevision)
            optional(it.tierId, ::text)
        }
        ordered(change.addedMarkets, { it.marketId.value }, ::assignment)
    }

    fun assignment(value: PolicyAssignment) {
        text(value.marketId.value)
        int(value.ordinal)
        text(value.matchingLineage)
        long(value.ownershipEpoch)
    }

    fun release(release: TradingPolicyRelease) {
        long(release.version)
        long(release.parentVersion)
        long(release.configurationVersion)
        digest(release.configurationHash)
        text(release.defaultTierId)
        ordered(release.assets, { it.assetId.value }) {
            text(it.assetId.value)
            int(it.scale)
            text(it.displayName)
            bool(it.enabled)
        }
        ordered(release.tiers, { it.tierId }) {
            text(it.tierId)
            text(it.displayName)
            bool(it.assignable)
        }
        ordered(release.markets, { it.marketId.value }, ::market)
    }

    private fun market(value: PolicyMarket) {
        text(value.marketId.value)
        text(value.baseAssetId.value)
        text(value.quoteAssetId.value)
        long(value.executionStep)
        long(value.entryStep)
        optional(value.marketOrderProtectionBps, ::int)
        text(value.status.name)
        long(value.marketRevision)
        collection(value.bands, ::band)
        ordered(value.limits, { it.orderType.name + "/" + it.side.name }) {
            text(it.orderType.name)
            text(it.side.name)
            optional(it.minimumAmount, ::long)
            optional(it.maximumAmount, ::long)
            collection(it.allowed.sortedBy { tif -> tif.name }) { tif -> text(tif.name) }
        }
        text(value.scheduleId)
        long(value.scheduleVersion)
        ordered(value.rates.entries, { it.key }) {
            text(it.key)
            rates(it.value)
        }
    }

    private fun band(value: PriceTickBand) {
        long(value.fromInclusive)
        long(value.tick)
    }

    private fun rates(value: MakerTakerFeeRates) {
        long(value.makerFeeRate.partsPerMillion)
        long(value.takerFeeRate.partsPerMillion)
    }

    fun stamp(
        value: PolicyStamp,
        termsHash: String = value.termsHash,
    ) {
        long(value.configurationVersion)
        long(value.policyVersion)
        long(value.marketRevision)
        long(value.memberRevision)
        text(value.tierId)
        bool(value.assigned)
        text(value.scheduleId)
        digest(value.releaseHash)
        digest(value.configurationHash)
        digest(termsHash)
    }

    fun context(
        value: TradingMarketContext,
        termsHash: String = requireNotNull(value.stamp).termsHash,
    ) {
        val market = value.market
        val rules = requireNotNull(market.rules)
        require(market.orderPolicy == null)
        int(value.ordinal)
        text(market.marketId.value)
        text(market.baseAssetId.value)
        text(market.quoteAssetId.value)
        int(market.baseAssetScale)
        long(market.priceTick)
        long(market.quantityStep)
        long(market.entryStep)
        optional(market.marketOrderProtectionBps, ::int)
        collection(rules.bands, ::band)
        optional(rules.minimumAmount, ::long)
        optional(rules.maximumAmount, ::long)
        val fees = value.feePolicySnapshot
        text(fees.productType.name)
        text(fees.feeTier.name)
        long(fees.scheduleVersion)
        rates(fees.feeRates)
        stamp(requireNotNull(value.stamp), termsHash)
    }

    fun decision(value: PolicyDecision) {
        long(value.changeSeq)
        text(value.changeId)
        digest(value.commandHash)
        text(value.outcome.name)
        long(value.logPosition)
        long(value.configurationVersion)
        long(value.policyVersion)
        optional(value.reason, ::text)
    }

    fun snapshot(value: PolicySnapshot) {
        optional(value.release, ::release)
        ordered(value.members, { it.userId.value }) {
            text(it.userId.value)
            long(it.revision)
            optional(it.tierId, ::text)
        }
        optional(value.decision, ::decision)
        optional(value.pending) {
            long(it.changeSeq)
            text(it.changeId)
            text(it.previousHash)
            digest(it.commandHash)
            int(it.totalBytes)
            collection(it.parts) { part -> optional(part, ::text) }
            bool(it.sealed)
            bool(it.locked)
        }
        long(value.appliedAt)
        long(value.legacyThrough)
    }

    fun frame(value: PolicyFrame) {
        text(value.action.name)
        text(value.lineage)
        long(value.changeSeq)
        text(value.changeId)
        text(value.previousHash)
        digest(value.commandHash)
        int(value.totalBytes)
        int(value.index)
        block(value.payload)
    }

    fun reply(value: PolicyReply) {
        text(value.status)
        optional(value.decision, ::decision)
    }
}
