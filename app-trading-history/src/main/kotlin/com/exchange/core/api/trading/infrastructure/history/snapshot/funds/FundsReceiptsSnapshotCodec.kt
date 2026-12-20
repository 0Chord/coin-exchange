package com.exchange.core.api.trading.infrastructure.history.snapshot.funds

import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotInput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotLimitOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.funds.FundsRoleSnapshotCodec.Companion.FOOTER_BYTES
import com.exchange.core.api.trading.infrastructure.history.snapshot.funds.FundsRoleSnapshotCodec.Companion.MAX_SNAPSHOT_BYTES
import com.exchange.core.api.trading.infrastructure.history.snapshot.result.MatchingResultSnapshotCodec
import com.exchange.core.common.MarketId
import com.exchange.core.trading.funding.state.FundsResultLimits
import com.exchange.core.trading.funding.state.FundsResultReceipt
import com.exchange.core.trading.funding.state.FundsResultRecoveryState
import com.exchange.core.trading.funding.state.FundsResultStreamRecovery
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.result.MatchingResultStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Instant

internal class FundsReceiptsSnapshotCodec(
    private val results: MatchingResultSnapshotCodec,
) {
    fun writeResults(
        output: SnapshotOutput,
        configuration: FundsDispatchConfiguration,
        state: FundsResultRecoveryState,
        hasExpiryProgress: Boolean,
    ) {
        val limits = state.limits
        output.writeInt(limits.maxResultEvents)
        output.writeLong(limits.maxSingleResultBytes)
        output.writeInt(limits.maxReceiptEntries)
        output.writeLong(limits.maxReceiptBytes)
        output.writeInt(limits.maxMarketReceiptEntries)
        output.writeLong(limits.maxMarketReceiptBytes)
        output.writeInt(state.streams.size)
        for (saved in state.streams) {
            output.text(saved.stream.marketId.value)
            output.writeLong(saved.resultThrough)
            output.writeLong(saved.settledEngineSequence)
            output.writeLong(saved.retiredThrough)
            output.writeLong(saved.retiredEngineSequence)
            if (configuration.inputContractVersion == 2) {
                output.writeLong(saved.settledMarketAdmissionSequence)
                output.writeLong(saved.retiredMarketAdmissionSequence)
            }
            if (hasExpiryProgress) {
                output.writeLong(saved.settledDispatchThrough)
                output.writeLong(saved.retiredDispatchThrough)
            }
            output.writeInt(saved.receiptEntries)
            output.writeLong(saved.receiptBytes)
        }
        output.writeLong(state.receiptBytes)
        output.writeInt(state.receipts.size)
        for (receipt in state.receipts) {
            require(receipt.result.stream.marketId in configuration.assignments.map { it.marketId })
            output.text(receipt.result.stream.marketId.value)
            output.writeLong(receipt.appliedAt.epochSecond)
            output.writeInt(receipt.appliedAt.nano)
            val frameLimit = resultFrameLimit(limits)
            val frame =
                ByteArrayOutputStream().use { bytes ->
                    SnapshotOutput(SnapshotLimitOutput(bytes, frameLimit.toLong(), "funds")).use { framed ->
                        results.writeResult(framed, receipt.result, configuration.inputContractVersion)
                    }
                    bytes.toByteArray()
                }
            output.blob(frame, frameLimit)
        }
    }

    fun readResults(
        input: SnapshotInput,
        configuration: FundsDispatchConfiguration,
        expectedLimits: FundsResultLimits,
        hasExpiryProgress: Boolean,
        remainingBytes: () -> Long,
    ): FundsResultRecoveryState {
        val limits =
            FundsResultLimits(
                maxResultEvents = input.readInt(),
                maxSingleResultBytes = input.readLong(),
                maxReceiptEntries = input.readInt(),
                maxReceiptBytes = input.readLong(),
                maxMarketReceiptEntries = input.readInt(),
                maxMarketReceiptBytes = input.readLong(),
            )
        require(limits == expectedLimits) { "funds result snapshot limits differ" }
        val streams = readStreams(input, configuration, hasExpiryProgress)
        val bytes = input.readLong()
        val budget = FundsReceiptBudget(streams, limits, bytes)
        val receiptCount = input.count(limits.maxReceiptEntries)
        require(budget.receiptCount == receiptCount) { "funds declared receipt entry totals differ" }
        val receipts =
            List(receiptCount) {
                readReceipt(input, configuration, limits, budget, remainingBytes)
            }
        budget.verifyTotals()
        return FundsResultRecoveryState(limits, streams, receipts, bytes)
    }

    private fun readStreams(
        input: SnapshotInput,
        configuration: FundsDispatchConfiguration,
        hasExpiryProgress: Boolean,
    ): List<FundsResultStreamRecovery> {
        val markets = configuration.assignments.map { it.marketId }
        require(input.count(markets.size) == markets.size) { "funds result snapshot stream coverage differs" }
        return markets.map { market ->
            require(MarketId(input.text()) == market) { "funds result snapshot stream order differs" }
            val dispatch = configuration.stream(market)
            val through = input.readLong()
            val engine = input.readLong()
            val retired = input.readLong()
            val retiredEngine = input.readLong()
            val settledAdmission = if (configuration.inputContractVersion == 2) input.readLong() else through
            val retiredAdmission = if (configuration.inputContractVersion == 2) input.readLong() else retired
            val settledDispatch = if (hasExpiryProgress) input.readLong() else through
            val retiredDispatch = if (hasExpiryProgress) input.readLong() else retired
            FundsResultStreamRecovery(
                stream =
                    MatchingResultStream(
                        matchingLineage = dispatch.matchingLineage,
                        fundsLineage = dispatch.fundsLineage,
                        marketId = market,
                        ownershipEpoch = dispatch.ownershipEpoch,
                        configurationVersion = dispatch.configurationVersion,
                    ),
                resultThrough = through,
                settledEngineSequence = engine,
                retiredThrough = retired,
                retiredEngineSequence = retiredEngine,
                receiptEntries = input.readInt(),
                receiptBytes = input.readLong(),
                settledMarketAdmissionSequence = settledAdmission,
                retiredMarketAdmissionSequence = retiredAdmission,
                settledDispatchThrough = settledDispatch,
                retiredDispatchThrough = retiredDispatch,
            )
        }
    }

    private fun readReceipt(
        input: SnapshotInput,
        configuration: FundsDispatchConfiguration,
        limits: FundsResultLimits,
        budget: FundsReceiptBudget,
        remainingBytes: () -> Long,
    ): FundsResultReceipt {
        val market = MarketId(input.text())
        budget.beginReceipt(market)
        val seconds = input.readLong()
        val nanos = input.readInt()
        require(nanos in 0..999_999_999) { "funds receipt time nanos differ" }
        val at = Instant.ofEpochSecond(seconds, nanos.toLong())
        val frameLength = input.readInt()
        val remainingLogicalBytes = budget.remainingFor(market)
        val maximumFrame =
            minOf(
                Math.multiplyExact(remainingLogicalBytes, 4L),
                remainingBytes() - FOOTER_BYTES,
            )
        require(frameLength.toLong() in 1..maximumFrame) { "funds result frame exceeds its bound" }
        val frame = ByteArrayInputStream(ByteArray(frameLength).also(input::readFully))
        val result =
            results.readResult(
                SnapshotInput(frame, "funds"),
                configuration.stream(market),
                configuration.manifest.markets.single { it.market.marketId == market },
                limits.maxResultEvents,
                configuration.inputContractVersion,
            )
        require(frame.available() == 0) { "funds result frame has trailing bytes" }
        budget.record(market, result.canonicalBytes)
        return FundsResultReceipt(result, at)
    }

    private fun resultFrameLimit(limits: FundsResultLimits): Int =
        Math
            .multiplyExact(limits.maxSingleResultBytes, 4L)
            .also {
                require(it in 1..MAX_SNAPSHOT_BYTES) { "funds result frame bound is unsupported" }
            }.toInt()
}
