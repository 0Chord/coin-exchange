package com.exchange.core.api.trading.infrastructure.history.snapshot.funds

import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotInput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.result.DispatchSnapshotCodec.Companion.MAX_RESERVATION_BYTES
import com.exchange.core.api.trading.infrastructure.history.snapshot.result.MatchingResultSnapshotCodec
import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.funding.recovery.FundsRoleRecoveryState
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStreamSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch

internal class FundsDispatchSnapshotCodec(
    private val results: MatchingResultSnapshotCodec,
    private val reservations: TradingHistoryCodec,
) {
    fun writeCancellations(
        output: SnapshotOutput,
        state: FundsRoleRecoveryState,
    ) {
        output.writeLong(state.lastCancellationSequence)
        output.writeInt(state.approvalInputs.size)
        for (original in state.approvalInputs) results.writeDispatch(output, original, 2)
        output.writeInt(state.cancellations.size)
        for (cancellation in state.cancellations) {
            results.writeDispatch(output, cancellation.input, 2)
            val terminal = cancellation.terminalReservation
            output.writeBoolean(terminal != null)
            if (terminal != null) {
                output.blob(reservations.encodeReservation(terminal), MAX_RESERVATION_BYTES)
                output.writeLong(checkNotNull(cancellation.terminalResultSequence))
                output.writeLong(checkNotNull(cancellation.terminalEngineSequence))
            }
        }
    }

    fun writeDispatch(
        output: SnapshotOutput,
        configuration: FundsDispatchConfiguration,
        snapshot: FundsDispatchSnapshot,
    ) {
        require(snapshot.streams.size == configuration.assignments.size)
        require(
            snapshot.streams
                .map { it.stream.marketId }
                .distinct()
                .size == snapshot.streams.size,
        )
        output.writeInt(snapshot.dispatchEntries)
        output.writeLong(snapshot.dispatchBytes)
        output.writeInt(snapshot.activeOrders)
        output.writeLong(snapshot.activeBytes)
        output.writeInt(snapshot.streams.size)
        val byMarket = snapshot.streams.associateBy { it.stream.marketId }
        require(byMarket.keys == configuration.assignments.map { it.marketId }.toSet()) { "funds snapshot stream coverage differs" }
        for (assignment in configuration.assignments) {
            val saved = byMarket.getValue(assignment.marketId)
            require(saved.stream == configuration.stream(saved.stream.marketId)) { "funds snapshot stream differs" }
            val context = configuration.manifest.markets.single { it.market.marketId == saved.stream.marketId }
            output.text(saved.stream.marketId.value)
            output.writeLong(saved.issued)
            output.writeLong(saved.matchingAppliedThrough)
            output.writeLong(saved.dispatchBytes)
            output.writeInt(saved.activeOrders)
            output.writeLong(saved.activeBytes)
            val limits = configuration.limits.marketLimits.getValue(saved.stream.marketId)
            require(saved.outstanding.size <= limits.maxDispatchEntries)
            require(
                saved.outstanding
                    .map { it.dispatchSequence }
                    .zipWithNext()
                    .all { (first, second) -> first < second },
            )
            output.writeInt(saved.outstanding.size)
            for (entry in saved.outstanding) {
                require(entry.stream == saved.stream && entry.context == context) { "funds snapshot envelope configuration differs" }
                if (configuration.inputContractVersion == 2) {
                    results.writeDispatch(output, entry, 2)
                } else {
                    output.writeLong(entry.dispatchSequence)
                    output.writeLong(entry.admissionSequence)
                    output.writeLong(entry.marketAdmissionSequence)
                    writeOrder(output, entry.order)
                    output.blob(reservations.encodeReservation(entry.reservation), MAX_RESERVATION_BYTES)
                }
            }
        }
    }

    fun readDispatch(
        input: SnapshotInput,
        configuration: FundsDispatchConfiguration,
    ): FundsDispatchSnapshot {
        val dispatchEntries = input.readInt()
        val dispatchBytes = input.readLong()
        val activeOrders = input.readInt()
        val activeBytes = input.readLong()
        val markets = configuration.assignments.map { it.marketId }
        require(input.count(markets.size) == markets.size) { "funds snapshot stream coverage differs" }
        var entryCount = 0
        val streams =
            markets.map { expectedMarket ->
                val market = MarketId(input.text())
                require(market == expectedMarket) { "funds snapshot stream order differs" }
                val stream = configuration.stream(market)
                val context = configuration.manifest.markets.single { it.market.marketId == market }
                val issued = input.readLong()
                val applied = input.readLong()
                val bytes = input.readLong()
                val active = input.readInt()
                val activeCharge = input.readLong()
                val remaining = configuration.limits.maxDispatchEntries - entryCount
                val count =
                    input.count(
                        minOf(
                            configuration.limits.marketLimits
                                .getValue(market)
                                .maxDispatchEntries,
                            remaining,
                        ),
                    )
                entryCount = Math.addExact(entryCount, count)
                val outstanding =
                    List(count) {
                        if (configuration.inputContractVersion == 2) {
                            results.readDispatch(
                                input,
                                { actual ->
                                    require(actual == market) { "funds dispatch market differs" }
                                    stream
                                },
                                { actual ->
                                    require(actual == market) { "funds dispatch context differs" }
                                    context
                                },
                                2,
                            )
                        } else {
                            FundsOrderDispatch(
                                stream,
                                input.readLong(),
                                input.readLong(),
                                input.readLong(),
                                readOrder(input),
                                reservations.decodeReservation(input.blob(MAX_RESERVATION_BYTES)),
                                context,
                            )
                        }
                    }
                FundsDispatchStreamSnapshot(stream, issued, applied, outstanding, bytes, active, activeCharge)
            }
        return FundsDispatchSnapshot(streams, dispatchEntries, dispatchBytes, activeOrders, activeBytes)
    }

    private fun writeOrder(
        output: SnapshotOutput,
        order: OrderAdmissionInput,
    ) {
        output.text(order.marketId.value)
        output.text(order.orderId.value)
        output.text(order.userId.value)
        output.text(order.side.name)
        output.text(order.orderType.name)
        output.text(order.timeInForce.name)
        output.writeLong(order.price?.value ?: -1L)
        output.writeLong(order.quantity?.value ?: -1L)
        if (order.orderType == OrderType.MARKET) {
            output.writeBoolean(order.quoteBudget != null)
            order.quoteBudget?.let { output.writeLong(it.value) }
        }
        if (order.timeInForce == TimeInForce.GTD) output.writeLong(requireNotNull(order.expiresAtEpochMillis))
    }

    private fun readOrder(input: SnapshotInput): OrderAdmissionInput {
        val marketId = MarketId(input.text())
        val orderId = OrderId(input.text())
        val userId = UserId(input.text())
        val side = Side.valueOf(input.text())
        val orderType = OrderType.valueOf(input.text())
        val timeInForce = TimeInForce.valueOf(input.text())
        val price = input.readLong()
        val quantity = input.readLong()
        val budget =
            if (orderType == OrderType.MARKET) {
                val presence = input.readUnsignedByte()
                require(presence in 0..1) { "invalid market budget presence" }
                if (presence == 1) Amount(input.readLong()) else null
            } else {
                null
            }
        val expiresAt = if (timeInForce == TimeInForce.GTD) input.readLong() else null
        return OrderAdmissionInput(
            marketId,
            orderId,
            userId,
            side,
            orderType,
            timeInForce,
            price.takeIf { it != -1L }?.let(::Price),
            quantity.takeIf { it != -1L }?.let(::Quantity),
            budget,
            expiresAtEpochMillis = expiresAt,
        )
    }
}
