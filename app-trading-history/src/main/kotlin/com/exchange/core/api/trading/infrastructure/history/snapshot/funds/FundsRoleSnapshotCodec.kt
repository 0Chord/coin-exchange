package com.exchange.core.api.trading.infrastructure.history.snapshot.funds

import com.exchange.core.api.trading.infrastructure.codec.ledger.SettlementFactCodec
import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.QueryFactsSnapshotCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotInput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotLimitInput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotLimitOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.result.DispatchSnapshotCodec.Companion.MAX_RESERVATION_BYTES
import com.exchange.core.api.trading.infrastructure.history.snapshot.result.MatchingResultSnapshotCodec
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.trading.funding.dispatch.FundsCancellationSnapshot
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.funding.recovery.FundsRoleRecoveryState
import com.exchange.core.trading.funding.state.FundsResultLimits
import com.exchange.core.trading.history.query.QueryFactsRecovery
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.execution.TradingLifecycle
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/** 자금 역할의 금융 투영과 전달 의무를 함께 담는다. 노드나 Archive를 시작하지 않는다. */
class FundsRoleSnapshotCodec {
    private val financial = BoundedTradingStateCodec()
    private val reservations = TradingHistoryCodec(MAX_RESERVATION_BYTES)
    private val results = MatchingResultSnapshotCodec()
    private val dispatches = FundsDispatchSnapshotCodec(results, reservations)
    private val receipts = FundsReceiptsSnapshotCodec(results)

    fun configurationBytes(configuration: FundsDispatchConfiguration): ByteArray = FundsConfigurationCodec.encode(configuration)

    fun write(
        state: FundsRoleRecoveryState,
        position: Long,
        target: OutputStream,
    ) {
        require(position >= 0)
        val saved = FundsSnapshotProjection.validatedState(state)
        require(saved.financial.manifest == saved.configuration.manifest) { "funds financial manifest differs" }
        require(
            saved.financial.lifecycle != TradingLifecycle.UNINITIALIZED,
        ) { "funds snapshot is not initialized" }
        val configuration = configurationBytes(saved.configuration)
        val base =
            ByteArrayOutputStream().use { bytes ->
                financial.write(
                    FundsSnapshotProjection.financialProjection(saved.financial),
                    position,
                    SnapshotLimitOutput(bytes, MAX_SNAPSHOT_BYTES, "funds"),
                )
                bytes.toByteArray()
            }
        val digest = MessageDigest.getInstance("SHA-256")
        val ledger = saved.ledger
        val resultState = checkNotNull(saved.results)
        val hasExpiryProgress =
            resultState.streams.any {
                it.settledDispatchThrough != it.resultThrough || it.retiredDispatchThrough != it.retiredThrough
            }
        val version =
            when {
                hasExpiryProgress && ledger != null -> GTD_LEDGER_VERSION
                hasExpiryProgress -> GTD_VERSION
                ledger != null -> FUNDS_LEDGER_VERSION
                else -> snapshotVersion(saved.configuration)
            }
        val hasPolicy = saved.financial.policySnapshot != null
        val maximum = snapshotLimit(saved.configuration, resultState.limits, ledger != null, hasPolicy)
        val checked = DigestOutputStream(SnapshotLimitOutput(target, maximum, "funds"), digest)
        val output = SnapshotOutput(checked)
        output.writeInt(MAGIC)
        output.writeInt(if (hasPolicy) version or POLICY_FLAG else version)
        output.writeLong(position)
        output.blob(configuration, MAX_CONFIGURATION_BYTES)
        output.blob(base, MAX_SNAPSHOT_BYTES.toInt())
        val assets =
            saved.configuration.manifest.markets
                .flatMap { listOf(it.market.baseAssetId, it.market.quoteAssetId) }
                .toSet()
        require(saved.assetTotals.keys.all { it in assets } && saved.assetTotals.values.all { it >= 0 })
        output.writeInt(saved.assetTotals.size)
        for ((asset, total) in saved.assetTotals.entries.sortedBy { it.key.value }) {
            output.text(asset.value)
            output.writeLong(total)
        }
        dispatches.writeDispatch(output, saved.configuration, saved.dispatch)
        receipts.writeResults(output, saved.configuration, resultState, hasExpiryProgress)
        if (saved.configuration.inputContractVersion == 2) dispatches.writeCancellations(output, saved)
        if (saved.configuration.queryRetention != null) {
            QueryFactsSnapshotCodec.write(output, checkNotNull(saved.queryAdmissions)) { framed, entry ->
                results.writeDispatch(framed, entry, saved.configuration.inputContractVersion)
            }
        }
        if (saved.configuration.queryRetention?.capabilityVersion == 2) {
            for (market in saved.querySettlements.keys.sortedBy { it.value }) {
                QueryFactsSnapshotCodec.write(output, saved.querySettlements.getValue(market), SettlementFactCodec::write)
            }
        }
        if (ledger != null) FundsLedgerSnapshotCodec.writeLedger(output, ledger, position)
        output.flush()
        checked.on(false)
        output.write(digest.digest())
        output.writeInt(END)
        output.flush()
    }

    fun read(
        source: InputStream,
        expected: FundsDispatchConfiguration,
        expectedPosition: Long,
        expectedResultLimits: FundsResultLimits = FundsResultLimits(),
    ): FundsRoleRecoveryState {
        require(expectedPosition >= 0)
        val digest = MessageDigest.getInstance("SHA-256")
        val limited = SnapshotLimitInput(source, MAX_SNAPSHOT_BYTES, "funds")
        val checked = DigestInputStream(limited, digest)
        val input = SnapshotInput(checked, "funds")
        require(input.readInt() == MAGIC) { "unsupported funds snapshot" }
        val encodedVersion = input.readInt()
        val hasPolicy = encodedVersion and POLICY_FLAG != 0
        val version = encodedVersion and POLICY_FLAG.inv()
        val hasLedger = version == FUNDS_LEDGER_VERSION || version == GTD_LEDGER_VERSION
        val hasExpiryProgress = version == GTD_VERSION || version == GTD_LEDGER_VERSION
        val legacyCompatible = version == LEGACY_VERSION && expected.queryRetention == null && expected.inputContractVersion == 1
        val supportedLedger = hasLedger && expected.queryRetention?.capabilityVersion == 2
        require(
            version == snapshotVersion(expected) || legacyCompatible || supportedLedger || version == GTD_VERSION,
        ) { "unsupported funds snapshot" }
        require(!hasExpiryProgress || expected.inputContractVersion == 2) { "GTD snapshot requires split input contract 2" }
        limited.restrictTo(snapshotLimit(expected, expectedResultLimits, hasLedger, hasPolicy))
        require(input.readLong() == expectedPosition) { "funds snapshot framework position differs" }
        require(input.blob(MAX_CONFIGURATION_BYTES).contentEquals(configurationBytes(expected))) {
            "funds snapshot configuration differs"
        }
        val saved = financial.read(ByteArrayInputStream(input.blob(limited.remaining.toInt())), expected.manifest, expectedPosition)
        require(hasPolicy == (saved.policySnapshot != null)) { "funds policy section differs" }
        require(saved.matching.markets.isEmpty()) { "funds snapshot must not contain a matching checkpoint" }
        require(saved.lifecycle != TradingLifecycle.UNINITIALIZED) { "funds snapshot is not initialized" }
        val totals = readAssetTotals(input, expected)
        val dispatch = dispatches.readDispatch(input, expected)
        val resultState =
            if (version == LEGACY_VERSION) {
                null
            } else {
                receipts.readResults(input, expected, expectedResultLimits, hasExpiryProgress) { limited.remaining }
            }
        val hasCancellations = expected.inputContractVersion == 2
        val lastCancellationSequence = if (hasCancellations) input.readLong() else 0L
        val approvalInputs =
            if (hasCancellations) {
                List(input.count(expected.limits.maxActiveOrders)) { readDispatch(input, expected) }
            } else {
                emptyList()
            }
        val cancellations = if (hasCancellations) readCancellations(input, expected) else emptyList()
        val queryAdmissions = readQueryAdmissions(input, expected)
        val querySettlements = readQuerySettlements(input, expected)
        val ledger = if (hasLedger) FundsLedgerSnapshotCodec.readLedger(input, expectedPosition) else null
        checked.on(false)
        val expectedDigest = ByteArray(32).also(input::readFully)
        require(MessageDigest.isEqual(digest.digest(), expectedDigest)) { "funds snapshot checksum differs" }
        require(input.readInt() == END && input.read() == -1) { "funds snapshot footer differs" }
        val state =
            FundsRoleRecoveryState(
                expected,
                FundsSnapshotProjection.fundingProjection(saved),
                dispatch,
                totals,
                resultState,
                approvalInputs,
                cancellations,
                lastCancellationSequence,
                queryAdmissions,
                querySettlements,
                ledger,
            )
        FundsSnapshotProjection.validatedState(state, expectedResultLimits)
        return state
    }

    private fun readAssetTotals(
        input: SnapshotInput,
        expected: FundsDispatchConfiguration,
    ): Map<AssetId, Long> {
        val assets =
            expected.manifest.markets
                .flatMap { listOf(it.market.baseAssetId, it.market.quoteAssetId) }
                .toSet()
        val totals = linkedMapOf<AssetId, Long>()
        repeat(input.count(assets.size)) {
            val asset = AssetId(input.text())
            val total = input.readLong()
            require(asset in assets && total >= 0) { "invalid funds snapshot asset total" }
            val previous = totals.put(asset, total)
            require(previous == null) { "invalid funds snapshot asset total" }
        }
        return totals
    }

    private fun readDispatch(
        input: DataInputStream,
        expected: FundsDispatchConfiguration,
    ): FundsOrderDispatch =
        results.readDispatch(
            input,
            expected::stream,
            { market -> expected.manifest.markets.single { it.market.marketId == market } },
            expected.inputContractVersion,
        )

    private fun readCancellations(
        input: SnapshotInput,
        expected: FundsDispatchConfiguration,
    ): List<FundsCancellationSnapshot> =
        List(input.count(expected.limits.maxDispatchEntries)) {
            val original = readDispatch(input, expected)
            if (input.readBoolean()) {
                FundsCancellationSnapshot(
                    original,
                    reservations.decodeReservation(input.blob(MAX_RESERVATION_BYTES)),
                    input.readLong(),
                    input.readLong(),
                )
            } else {
                FundsCancellationSnapshot(original)
            }
        }

    private fun readQueryAdmissions(
        input: SnapshotInput,
        expected: FundsDispatchConfiguration,
    ): QueryFactsRecovery<FundsOrderDispatch>? =
        expected.queryRetention?.let { retention ->
            QueryFactsSnapshotCodec.read(
                input,
                retention.maxEntries,
                retention.maxBytes,
                readEntry = { framed -> readDispatch(framed, expected) },
                charge = { it.dispatchCanonicalBytes },
            )
        }

    private fun readQuerySettlements(
        input: SnapshotInput,
        expected: FundsDispatchConfiguration,
    ): Map<MarketId, QueryFactsRecovery<SettlementFact>> {
        val retention = expected.queryRetention
        if (retention?.capabilityVersion != 2) return emptyMap()
        return retention.marketLimits.keys.sortedBy { it.value }.associateWith { market ->
            val limits = retention.marketLimits.getValue(market)
            QueryFactsSnapshotCodec.read(
                input,
                minOf(limits.maxEntries, retention.maxEntries),
                minOf(limits.maxBytes, retention.maxBytes),
                SettlementFact.MAX_CANONICAL_BYTES,
                readEntry = SettlementFactCodec::read,
                charge = SettlementFact::canonicalBytes,
            )
        }
    }

    private fun snapshotLimit(
        configuration: FundsDispatchConfiguration,
        limits: FundsResultLimits,
        hasLedger: Boolean,
        hasPolicy: Boolean,
    ): Long {
        var maximum = limits.snapshotByteUpperBound(configuration)
        if (hasLedger) maximum = Math.addExact(maximum, FundsLedgerRecovery.SNAPSHOT_BYTES)
        if (hasPolicy) {
            require(configuration.inputContractVersion == 2)
            maximum = Math.addExact(maximum, PolicyCodec.MAX_SNAPSHOT_BYTES.toLong() + Int.SIZE_BYTES)
        }
        require(maximum in 1..MAX_SNAPSHOT_BYTES)
        return maximum
    }

    private fun snapshotVersion(configuration: FundsDispatchConfiguration): Int =
        when {
            configuration.queryRetention?.capabilityVersion == 2 -> SETTLEMENT_QUERY_VERSION
            configuration.queryRetention != null -> QUERY_VERSION
            configuration.inputContractVersion == 2 -> CANCELLATION_VERSION
            else -> VERSION
        }

    companion object {
        private const val POLICY_FLAG = 0x100
        private const val MAGIC = 0x46525350
        private const val VERSION = 2
        private const val LEGACY_VERSION = 1
        private const val CANCELLATION_VERSION = 3
        private const val QUERY_VERSION = 4
        private const val SETTLEMENT_QUERY_VERSION = 5
        private const val FUNDS_LEDGER_VERSION = 6
        private const val GTD_VERSION = 7
        private const val GTD_LEDGER_VERSION = 8
        internal const val FOOTER_BYTES = 36L
        private const val END = 0x46524531
        internal const val MAX_CONFIGURATION_BYTES = 256 * 1_024
        internal const val MAX_SNAPSHOT_BYTES = 128L * 1_024 * 1_024
    }
}
