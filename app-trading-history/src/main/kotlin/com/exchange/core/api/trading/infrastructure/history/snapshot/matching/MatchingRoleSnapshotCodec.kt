package com.exchange.core.api.trading.infrastructure.history.snapshot.matching

import com.exchange.core.api.trading.infrastructure.history.snapshot.QueryFactsSnapshotCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotInput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotLimitInput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotLimitOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.result.MatchingResultSnapshotCodec
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.trading.history.query.QueryFactsRecovery
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingRoleRecoveryState
import com.exchange.core.trading.protocol.MatchingStreamRecovery
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.execution.TradingLifecycle
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/** 매칭 역할만의 복구 형식이다. 금융 상태나 실행 중인 매칭 후보는 직렬화하지 않는다. */
class MatchingRoleSnapshotCodec {
    private val results = MatchingResultSnapshotCodec()

    fun configurationBytes(configuration: MatchingIntakeConfiguration): ByteArray = MatchingConfigurationCodec.encode(configuration)

    fun write(
        state: MatchingRoleRecoveryState,
        position: Long,
        target: OutputStream,
    ) {
        require(position >= 0)
        ReservedMatchingState(state.configuration).restore(state)
        val digest = MessageDigest.getInstance("SHA-256")
        val checked = DigestOutputStream(SnapshotLimitOutput(target, snapshotLimit(state.configuration), "matching"), digest)
        val output = SnapshotOutput(checked)
        output.writeInt(MAGIC)
        val hasExpiryProgress =
            state.lastMatchingTimeEpochMillis != 0L || state.streams.any { it.settledDispatchThrough != it.fundsSettledThrough }
        output.writeInt(if (hasExpiryProgress) GTD_VERSION else snapshotVersion(state.configuration))
        output.writeLong(position)
        output.blob(configurationBytes(state.configuration), MAX_CONFIGURATION_BYTES)
        output.writeInt(state.lifecycle.ordinal)
        output.writeInt(state.resultEntries)
        output.writeLong(state.resultBytes)
        output.writeInt(state.activeOrders)
        output.writeLong(state.activeBytes)
        output.writeInt(state.matching.markets.size)
        for (market in state.matching.markets) {
            output.text(market.marketId.value)
            output.writeLong(market.lastEngineSequence)
            output.writeInt(market.orders.size)
            for (order in market.orders) {
                output.text(order.orderId.value)
                output.text(order.userId.value)
                output.writeInt(order.side.ordinal)
                output.writeLong(order.price.value)
                output.writeLong(order.originalQuantity.value)
                output.writeLong(order.remainingQuantity.value)
            }
        }
        output.writeInt(state.active.size)
        for (entry in state.active) results.writeDispatch(output, entry, state.configuration.inputContractVersion)
        output.writeInt(state.streams.size)
        for (stream in state.streams) {
            output.text(stream.stream.marketId.value)
            output.writeLong(stream.appliedThrough)
            output.writeLong(stream.lastSourceAdmissionSequence)
            if (state.configuration.inputContractVersion == 2) output.writeLong(stream.lastSourceMarketAdmissionSequence)
            output.writeLong(stream.resultIssued)
            output.writeLong(stream.fundsSettledThrough)
            if (hasExpiryProgress) output.writeLong(stream.settledDispatchThrough)
            output.writeLong(stream.settledEngineSequence)
            output.writeLong(stream.resultBytes)
            output.writeInt(stream.activeOrders)
            output.writeLong(stream.activeBytes)
            output.writeInt(stream.outstanding.size)
            for (result in stream.outstanding) results.writeResult(output, result, state.configuration.inputContractVersion)
        }
        if (state.configuration.queryRetention != null) {
            output.writeInt(state.configuration.markets.size)
            for (context in state.configuration.markets) {
                output.text(context.market.marketId.value)
                QueryFactsSnapshotCodec.write(output, state.queryResults.getValue(context.market.marketId)) { framed, result ->
                    results.writeResult(framed, result, state.configuration.inputContractVersion)
                }
            }
        }
        if (hasExpiryProgress) output.writeLong(state.lastMatchingTimeEpochMillis)
        output.flush()
        checked.on(false)
        output.write(digest.digest())
        output.writeInt(END)
        output.flush()
    }

    fun read(
        source: InputStream,
        expected: MatchingIntakeConfiguration,
        expectedPosition: Long,
    ): MatchingRoleRecoveryState {
        require(expectedPosition >= 0)
        val digest = MessageDigest.getInstance("SHA-256")
        val checked = DigestInputStream(SnapshotLimitInput(source, snapshotLimit(expected), "matching"), digest)
        val input = SnapshotInput(checked, "matching")
        require(input.readInt() == MAGIC) { "unsupported matching snapshot" }
        val version = input.readInt()
        val hasExpiryProgress = version == GTD_VERSION
        require(version == snapshotVersion(expected) || (hasExpiryProgress && expected.inputContractVersion == 2)) {
            "unsupported matching snapshot"
        }
        require(input.readLong() == expectedPosition) { "matching snapshot framework position differs" }
        require(input.blob(MAX_CONFIGURATION_BYTES).contentEquals(configurationBytes(expected))) {
            "matching snapshot configuration differs"
        }
        val lifecycle = input.enum<TradingLifecycle>()
        val resultEntries = input.readInt()
        val resultBytes = input.readLong()
        val activeOrders = input.readInt()
        val activeBytes = input.readLong()
        val owned = expected.markets.map { it.market.marketId }.toSet()
        val checkpoint = readCheckpoint(input, expected, owned)
        val active =
            List(input.count(expected.limits.maxActiveOrders)) {
                results.readDispatch(input, expected::stream, expected::context, expected.inputContractVersion)
            }
        val streams = readStreams(input, expected, owned, hasExpiryProgress)
        val queryResults = readQueryResults(input, expected, owned)
        val lastMatchingTime = if (hasExpiryProgress) input.readLong() else 0L
        checked.on(false)
        val checksum = ByteArray(32).also(input::readFully)
        require(MessageDigest.isEqual(digest.digest(), checksum)) { "matching snapshot checksum differs" }
        require(input.readInt() == END && input.read() == -1) { "matching snapshot footer differs" }
        val state =
            MatchingRoleRecoveryState(
                expected,
                lifecycle,
                checkpoint,
                active,
                streams,
                resultEntries,
                resultBytes,
                activeOrders,
                activeBytes,
                queryResults,
                lastMatchingTimeEpochMillis = lastMatchingTime,
            )
        ReservedMatchingState(expected).restore(state)
        return state
    }

    private fun readCheckpoint(
        input: SnapshotInput,
        expected: MatchingIntakeConfiguration,
        owned: Set<MarketId>,
    ): MatchingCheckpoint {
        var checkpointOrders = 0
        return MatchingCheckpoint(
            List(input.count(owned.size)) {
                val market = MarketId(input.text())
                require(market in owned) { "unassigned checkpoint market" }
                val sequence = input.readLong()
                val count =
                    input.count(
                        minOf(
                            expected.limits.marketLimits
                                .getValue(market)
                                .maxActiveOrders,
                            expected.limits.maxActiveOrders - checkpointOrders,
                        ),
                    )
                checkpointOrders = Math.addExact(checkpointOrders, count)
                MatchingCheckpoint.Market(
                    market,
                    sequence,
                    List(count) {
                        MatchingCheckpoint.Order(
                            OrderId(input.text()),
                            UserId(input.text()),
                            input.enum(),
                            Price(input.readLong()),
                            Quantity(input.readLong()),
                            Quantity(input.readLong()),
                        )
                    },
                )
            },
        )
    }

    private fun readStreams(
        input: SnapshotInput,
        expected: MatchingIntakeConfiguration,
        owned: Set<MarketId>,
        hasExpiryProgress: Boolean,
    ): List<MatchingStreamRecovery> {
        var resultsRead = 0
        return List(input.count(owned.size)) {
            val market = MarketId(input.text())
            require(market in owned) { "unassigned matching stream" }
            val applied = input.readLong()
            val source = input.readLong()
            val sourceMarket = if (expected.inputContractVersion == 2) input.readLong() else applied
            val issued = input.readLong()
            val settled = input.readLong()
            val settledDispatch = if (hasExpiryProgress) input.readLong() else settled
            val engine = input.readLong()
            val bytes = input.readLong()
            val localActive = input.readInt()
            val localActiveBytes = input.readLong()
            val count =
                input.count(
                    minOf(
                        expected.limits.marketLimits
                            .getValue(market)
                            .maxResultEntries,
                        expected.limits.maxResultEntries - resultsRead,
                    ),
                )
            resultsRead = Math.addExact(resultsRead, count)
            MatchingStreamRecovery(
                expected.stream(market),
                applied,
                source,
                issued,
                settled,
                engine,
                List(count) {
                    results.readResult(
                        input,
                        expected.stream(market),
                        expected.context(market),
                        expected.limits.maxResultEvents,
                        expected.inputContractVersion,
                    )
                },
                bytes,
                localActive,
                localActiveBytes,
                sourceMarket,
                settledDispatchThrough = settledDispatch,
            )
        }
    }

    private fun readQueryResults(
        input: SnapshotInput,
        expected: MatchingIntakeConfiguration,
        owned: Set<MarketId>,
    ): Map<MarketId, QueryFactsRecovery<MatchingResultEnvelope>> =
        expected.queryRetention?.let { retention ->
            require(input.count(owned.size) == owned.size) { "query snapshot stream coverage differs" }
            val maxEntryBytes =
                if (retention.capabilityVersion == 2) {
                    maxOf(expected.limits.maxSingleResultBytes, SettlementFact.MAX_CANONICAL_BYTES)
                } else {
                    expected.limits.maxSingleResultBytes
                }
            var totalEntries = 0
            var totalBytes = 0L
            expected.markets.associate { context ->
                val market = context.market.marketId
                require(MarketId(input.text()) == market) { "query snapshot stream order differs" }
                val local = retention.marketLimits.getValue(market)
                val facts =
                    QueryFactsSnapshotCodec.read(
                        input,
                        minOf(local.maxEntries, retention.maxEntries - totalEntries),
                        minOf(local.maxBytes, retention.maxBytes - totalBytes),
                        maxEntryBytes,
                        readEntry = { framed ->
                            results.readResult(
                                framed,
                                expected.stream(market),
                                context,
                                expected.limits.maxResultEvents,
                                expected.inputContractVersion,
                            )
                        },
                        charge = expected::queryResultCharge,
                    )
                totalEntries = Math.addExact(totalEntries, facts.entries.size)
                totalBytes = Math.addExact(totalBytes, facts.retainedBytes)
                market to facts
            }
        } ?: emptyMap()

    private fun snapshotLimit(configuration: MatchingIntakeConfiguration): Long =
        configuration.snapshotByteUpperBound.also {
            require(it in 1..MAX_SNAPSHOT_BYTES)
        }

    private fun snapshotVersion(configuration: MatchingIntakeConfiguration): Int =
        if (configuration.queryRetention != null) {
            QUERY_VERSION
        } else if (configuration.inputContractVersion == 2) {
            CANCELLATION_VERSION
        } else {
            VERSION
        }

    companion object {
        private const val MAGIC = 0x4D525350
        private const val VERSION = 1
        private const val CANCELLATION_VERSION = 2
        private const val QUERY_VERSION = 3
        private const val GTD_VERSION = 4
        private const val END = 0x4D524531
        internal const val MAX_CONFIGURATION_BYTES = 256 * 1_024
        private const val MAX_SNAPSHOT_BYTES = 128L * 1_024 * 1_024
    }
}
