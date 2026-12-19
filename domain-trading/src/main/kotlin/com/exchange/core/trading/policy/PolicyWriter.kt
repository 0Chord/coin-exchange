package com.exchange.core.trading.policy

import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.HexFormat

internal class PolicyWriter {
    private var buffer = ByteBuffer.allocate(512)
    private val utf8 = Comparator<String> { left, right -> Arrays.compareUnsigned(left.encodeToByteArray(), right.encodeToByteArray()) }

    fun bytes(): ByteArray = buffer.array().copyOf(buffer.position())

    private fun space(size: Int): ByteBuffer {
        if (size > buffer.remaining()) {
            val required = Math.addExact(buffer.position(), size)
            val capacity = maxOf(required, buffer.capacity() * 2)
            buffer = ByteBuffer.allocate(capacity).put(buffer.flip())
        }
        return buffer
    }

    fun int(value: Int) {
        space(Int.SIZE_BYTES).putInt(value)
    }

    fun long(value: Long) {
        space(Long.SIZE_BYTES).putLong(value)
    }

    fun bool(value: Boolean) {
        space(1).put(if (value) 1 else 0)
    }

    private fun raw(bytes: ByteArray) {
        space(bytes.size).put(bytes)
    }

    fun text(value: String) {
        if (value.any { it.code >= 128 }) {
            block(value.encodeToByteArray(throwOnInvalidSequence = true))
            return
        }
        val out = space(Int.SIZE_BYTES + value.length)
        out.putInt(value.length)
        for (char in value) out.put(char.code.toByte())
    }

    fun digest(value: String) {
        require(value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' })
        raw(HexFormat.of().parseHex(value))
    }

    fun block(value: ByteArray) {
        int(value.size)
        raw(value)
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
        includeTermsHash: Boolean = true,
    ) {
        long(value.configurationVersion)
        long(value.policyVersion)
        long(value.marketRevision)
        long(value.memberRevision)
        text(value.tierId)
        bool(value.assigned)
        text(value.scheduleId)
        raw(HexFormat.of().parseHex(value.releaseHash))
        raw(HexFormat.of().parseHex(value.configurationHash))
        raw(if (includeTermsHash) HexFormat.of().parseHex(value.termsHash) else EMPTY_DIGEST)
    }

    fun context(
        value: TradingMarketContext,
        includeTermsHash: Boolean = true,
    ) {
        val market = value.market
        val rules = market.rules
        require(rules.isPublished)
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
        stamp(requireNotNull(value.stamp), includeTermsHash)
    }

    fun initialRules(rules: OrderRules) {
        require(rules.isConfigured)
        val unit = requireNotNull(rules.initial)
        text(unit.assetId.value)
        int(unit.scale)
        long(requireNotNull(rules.minimumAmount))
        long(requireNotNull(rules.maximumAmount))
        collection(rules.bands, ::band)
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

    private companion object {
        val EMPTY_DIGEST = ByteArray(32)
    }
}
