package com.exchange.core.api.trading.infrastructure.history.snapshot.result

import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotInput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotOutput
import com.exchange.core.common.MarketId
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.io.DataInputStream
import java.io.DataOutputStream

/** 신규 전용 v1 바이트를 유지하고 취소 계약의 v2 종류를 명시한다. */
class MatchingResultSnapshotCodec {
    private val dispatches = DispatchSnapshotCodec()
    private val events = MatchingEventsSnapshotCodec(dispatches)

    fun writeResult(
        output: DataOutputStream,
        value: MatchingResultEnvelope,
        version: Int = 1,
    ) = events.writeResult(writer(output), value, version)

    fun readResult(
        input: DataInputStream,
        stream: FundsDispatchStream,
        context: TradingMarketContext,
        maximumEvents: Int,
        version: Int = 1,
    ): MatchingResultEnvelope = events.readResult(reader(input), stream, context, maximumEvents, version)

    fun writeDispatch(
        output: DataOutputStream,
        value: FundsOrderDispatch,
        version: Int = 1,
    ) = dispatches.writeDispatch(writer(output), value, version)

    fun readDispatch(
        input: DataInputStream,
        streamFor: (MarketId) -> FundsDispatchStream,
        contextFor: (MarketId) -> TradingMarketContext,
        version: Int = 1,
    ): FundsOrderDispatch = dispatches.readDispatch(reader(input), streamFor, contextFor, version)

    private fun reader(input: DataInputStream): SnapshotInput = if (input is SnapshotInput) input else SnapshotInput(input, "matching")

    private fun writer(output: DataOutputStream): SnapshotOutput = if (output is SnapshotOutput) output else SnapshotOutput(output)
}
