package com.exchange.core.api.trading.infrastructure.history

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.io.DataInputStream
import java.io.DataOutputStream

/** 신규 전용 v1 바이트를 유지하고 취소 계약의 v2 종류를 명시한다. */
internal class MatchingResultSnapshotCodec {
    private val reservations = TradingHistoryCodec(MAX_RESERVATION_BYTES)

    fun writeResult(
        output: DataOutputStream,
        value: MatchingResultEnvelope,
        version: Int = 1,
    ) = output.result(value, version)

    fun readResult(
        input: DataInputStream,
        stream: FundsDispatchStream,
        context: TradingMarketContext,
        maximumEvents: Int,
        version: Int = 1,
    ): MatchingResultEnvelope = input.result(stream, context, maximumEvents, version)

    fun writeDispatch(
        output: DataOutputStream,
        value: FundsOrderDispatch,
        version: Int = 1,
    ) = output.dispatch(value, version)

    fun readDispatch(
        input: DataInputStream,
        streamFor: (MarketId) -> FundsDispatchStream,
        contextFor: (MarketId) -> TradingMarketContext,
        version: Int = 1,
    ): FundsOrderDispatch = input.dispatch(streamFor, contextFor, version)

    private fun DataOutputStream.result(
        value: MatchingResultEnvelope,
        version: Int,
    ) {
        require(version in 1..2 && value.formatVersion == version) { "matching result contract differs" }
        if (version == 2) writeInt(version)
        writeLong(value.resultSequence)
        dispatch(value.input, version)
        writeInt(value.outcome.ordinal)
        writeInt(value.reason?.ordinal ?: -1)
        if (value.outcome == MatchingOutcome.EXPIRED || value.reason == MatchingNotExecutedReason.EXPIRED) {
            require(version == 2)
            val expiresAt = requireNotNull(value.input.order.expiresAtEpochMillis)
            val expiredAt = requireNotNull(value.expiredAtEpochMillis)
            require(expiredAt >= expiresAt)
            writeLong(expiredAt)
        } else {
            require(value.expiredAtEpochMillis == null)
        }
        writeLong(value.engineSequenceBefore)
        writeLong(value.engineSequenceAfter)
        writeInt(value.events.size)
        for (event in value.events) {
            when (event) {
                is TradeExecuted -> {
                    writeInt(1)
                    writeLong(event.engineSequence)
                    text(event.makerOrderId.value)
                    text(event.takerOrderId.value)
                    text(event.makerUserId.value)
                    text(event.takerUserId.value)
                    writeInt(event.side.ordinal)
                    writeLong(event.price.value)
                    writeLong(event.quantity.value)
                }

                is OrderEnteredBook -> {
                    writeInt(2)
                    writeLong(event.engineSequence)
                    text(event.orderId.value)
                    text(event.userId.value)
                    writeInt(event.side.ordinal)
                    writeLong(event.price.value)
                    writeLong(event.remainingQuantity.value)
                }

                is OrderCancelled -> {
                    require(version == 2) { "legacy result cannot contain a cancellation" }
                    writeInt(3)
                    writeLong(event.engineSequence)
                    text(event.orderId.value)
                    text(event.userId.value)
                    writeLong(event.remainingQuantity.value)
                }

                is OrderCancelRejected -> {
                    require(version == 2) { "legacy result cannot contain a cancellation" }
                    writeInt(4)
                    writeLong(event.engineSequence)
                    text(event.orderId.value)
                    text(event.userId.value)
                    text(event.reason)
                }

                is LimitOrderTerminated -> {
                    require(version == 2)
                    writeInt(if (event is LimitFokTerminated) 7 else 6)
                    writeLong(event.engineSequence)
                    text(event.orderId.value)
                    writeLong(event.filledQuantity.value)
                    writeLong(event.cancelledQuantity.value)
                }

                is MarketOrderTerminated -> {
                    writeInt(5)
                    writeLong(event.engineSequence)
                    text(event.orderId.value)
                    text(event.userId.value)
                    writeInt(event.side.ordinal)
                    writeInt(event.reason.ordinal)
                    writeLong(event.executedQuantity.value)
                    writeLong(event.executedQuoteAmount.value)
                    writeLong(event.actualFee.value)
                    nullableLong(event.remainingQuantity?.value)
                    nullableLong(event.unusedQuoteBudget?.value)
                    nullableLong(event.referencePrice?.value)
                }
            }
        }
        writeInt(value.effects.size)
        for (effect in value.effects) {
            dispatch(effect.origin, version)
            writeLong(effect.beforeQuantity?.value ?: -1L)
            writeLong(effect.afterQuantity?.value ?: -1L)
            writeInt(effect.disposition.ordinal)
        }
    }

    private fun DataInputStream.result(
        stream: FundsDispatchStream,
        context: TradingMarketContext,
        maximumEvents: Int,
        version: Int,
    ): MatchingResultEnvelope {
        require(version in 1..2) { "unsupported matching result contract" }
        if (version == 2) require(readInt() == version) { "matching result version differs" }
        val market = stream.marketId

        fun expectedStream(actual: MarketId): FundsDispatchStream {
            require(actual == market) { "result snapshot dispatch market differs" }
            return stream
        }
        val sequence = readLong()
        val original = dispatch(::expectedStream, { context }, version)
        val outcome = enum<MatchingOutcome>()
        val reasonCode = readInt()
        val reason =
            if (reasonCode ==
                -1
            ) {
                null
            } else {
                requireNotNull(MatchingNotExecutedReason.entries.getOrNull(reasonCode)) { "invalid matching rejection reason" }
            }
        val expiredAt =
            if (outcome == MatchingOutcome.EXPIRED || reason == MatchingNotExecutedReason.EXPIRED) {
                require(version == 2)
                readLong().also { require(it >= requireNotNull(original.order.expiresAtEpochMillis)) }
            } else {
                null
            }
        val before = readLong()
        val after = readLong()
        val events =
            List(count(maximumEvents)) {
                when (val kind = readInt()) {
                    1 -> {
                        TradeExecuted(
                            market,
                            readLong(),
                            OrderId(text()),
                            OrderId(text()),
                            UserId(text()),
                            UserId(text()),
                            enum(),
                            Price(readLong()),
                            Quantity(readLong()),
                        )
                    }

                    2 -> {
                        OrderEnteredBook(
                            market,
                            readLong(),
                            OrderId(text()),
                            UserId(text()),
                            enum(),
                            Price(readLong()),
                            Quantity(readLong()),
                        )
                    }

                    3 -> {
                        require(version == 2) { "legacy result cannot contain a cancellation" }
                        OrderCancelled(market, readLong(), OrderId(text()), UserId(text()), Quantity(readLong()))
                    }

                    4 -> {
                        require(version == 2) { "legacy result cannot contain a cancellation" }
                        OrderCancelRejected(market, readLong(), OrderId(text()), UserId(text()), text())
                    }

                    5 -> {
                        MarketOrderTerminated(
                            market,
                            readLong(),
                            OrderId(text()),
                            UserId(text()),
                            enum(),
                            enum<MarketOrderTerminationReason>(),
                            Quantity(readLong()),
                            Amount(readLong()),
                            Amount(readLong()),
                            nullableLong()?.let(::Quantity),
                            nullableLong()?.let(::Amount),
                            nullableLong()?.let(::Price),
                        )
                    }

                    6, 7 -> {
                        require(version == 2)
                        val engineSequence = readLong()
                        val orderId = OrderId(text())
                        val filled = Quantity(readLong())
                        val cancelled = Quantity(readLong())
                        if (kind == 7) {
                            LimitFokTerminated(market, engineSequence, orderId, filled, cancelled)
                        } else {
                            LimitIocTerminated(market, engineSequence, orderId, filled, cancelled)
                        }
                    }

                    else -> {
                        throw IllegalArgumentException("invalid matching event type")
                    }
                }
            }
        val effects =
            List(count(Math.addExact(maximumEvents, 1))) {
                MatchingOrderEffect(
                    dispatch(::expectedStream, { context }, version),
                    readLong().takeIf { it != -1L }?.let(::Quantity),
                    readLong().takeIf { it != -1L }?.let(::Quantity),
                    enum(),
                )
            }
        return MatchingResultEnvelope(
            MatchingResultStream(stream.matchingLineage, stream.fundsLineage, market, stream.ownershipEpoch, stream.configurationVersion),
            sequence,
            original,
            outcome,
            reason,
            before,
            after,
            events,
            effects,
            expiredAtEpochMillis = expiredAt,
        )
    }

    private fun DataOutputStream.dispatch(
        value: FundsOrderDispatch,
        version: Int,
    ) {
        require(version in 1..2 && value.inputContractVersion == version) { "matching input contract differs" }
        require(version == 2 || !value.isCancellation) { "legacy input cannot contain a cancellation" }
        if (version == 2) {
            writeInt(version)
            writeInt(if (value.isCancellation) CANCEL_INPUT else NEW_INPUT)
        }
        text(value.stream.marketId.value)
        writeLong(value.dispatchSequence)
        writeLong(value.admissionSequence)
        writeLong(value.marketAdmissionSequence)
        val order = value.order
        require(order.timeInForce != TimeInForce.FOK || version == 2) { "FOK requires split input contract 2" }
        text(order.marketId.value)
        text(order.orderId.value)
        text(order.userId.value)
        writeInt(order.side.ordinal)
        writeInt(order.orderType.ordinal)
        writeInt(order.timeInForce.ordinal)
        writeLong(order.price?.value ?: -1L)
        writeLong(order.quantity?.value ?: -1L)
        if (order.orderType == OrderType.MARKET) nullableLong(order.quoteBudget?.value)
        if (order.timeInForce == TimeInForce.GTD) {
            require(version == 2 && order.orderType == OrderType.LIMIT)
            writeLong(requireNotNull(order.expiresAtEpochMillis))
        } else {
            require(order.expiresAtEpochMillis == null)
        }
        blob(reservations.encodeReservation(value.reservation), MAX_RESERVATION_BYTES)
        if (version == 2) {
            value.cancel?.let {
                text(it.cancelId)
                text(it.requestToken.userId.value)
                writeInt(it.requestToken.channel)
                writeLong(it.requestToken.epoch)
                writeLong(it.requestToken.sequence)
                writeLong(it.cancelSequence)
                writeLong(it.targetInputSequence)
            }
        }
    }

    private fun DataInputStream.dispatch(
        streamFor: (MarketId) -> FundsDispatchStream,
        contextFor: (MarketId) -> TradingMarketContext,
        version: Int,
    ): FundsOrderDispatch {
        require(version in 1..2) { "unsupported matching input contract" }
        val kind =
            if (version == 2) {
                require(readInt() == version) { "matching input version differs" }
                readInt().also { require(it == NEW_INPUT || it == CANCEL_INPUT) { "invalid matching input kind" } }
            } else {
                NEW_INPUT
            }
        val market = MarketId(text())
        val stream = streamFor(market)
        val dispatch = readLong()
        val admission = readLong()
        val marketAdmission = readLong()
        val orderMarketId = MarketId(text())
        val orderId = OrderId(text())
        val userId = UserId(text())
        val side = enum<Side>()
        val orderType = enum<OrderType>()
        val timeInForce = enum<TimeInForce>()
        require(timeInForce != TimeInForce.FOK || version == 2) { "FOK requires split input contract 2" }
        val price = readLong()
        val quantity = readLong()
        val budget = if (orderType == OrderType.MARKET) nullableLong()?.let(::Amount) else null
        val expiresAt =
            if (timeInForce == TimeInForce.GTD) {
                require(version == 2 && orderType == OrderType.LIMIT)
                readLong()
            } else {
                null
            }
        val order =
            OrderAdmissionInput(
                orderMarketId,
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
        val reservation = reservations.decodeReservation(blob(MAX_RESERVATION_BYTES))
        val cancel =
            if (kind == CANCEL_INPUT) {
                FundsCancelDispatch(
                    text(),
                    RequestToken(UserId(text()), readInt(), readLong(), readLong()),
                    readLong(),
                    readLong(),
                )
            } else {
                null
            }
        return FundsOrderDispatch(stream, dispatch, admission, marketAdmission, order, reservation, contextFor(market), cancel, version)
    }

    private fun DataOutputStream.nullableLong(value: Long?) {
        writeBoolean(value != null)
        if (value != null) writeLong(value)
    }

    private fun DataInputStream.nullableLong(): Long? {
        val presence = readUnsignedByte()
        require(presence in 0..1) { "invalid optional number presence" }
        return if (presence == 1) readLong() else null
    }

    private inline fun <reified E : Enum<E>> DataInputStream.enum(): E =
        enumValues<E>().getOrNull(readInt())
            ?: throw IllegalArgumentException("invalid matching snapshot enum")

    private fun DataOutputStream.text(value: String) = blob(value.toByteArray(Charsets.UTF_8), MAX_TEXT_BYTES)

    private fun DataInputStream.text(): String {
        val bytes = blob(MAX_TEXT_BYTES)
        return bytes.toString(Charsets.UTF_8).also { require(it.toByteArray(Charsets.UTF_8).contentEquals(bytes)) }
    }

    private fun DataOutputStream.blob(
        bytes: ByteArray,
        maximum: Int,
    ) {
        require(bytes.size in 1..maximum)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.blob(maximum: Int): ByteArray {
        val length = readInt()
        require(length in 1..maximum) { "matching snapshot value length exceeds its bound" }
        return ByteArray(length).also(::readFully)
    }

    private fun DataInputStream.count(maximum: Int): Int =
        readInt().also {
            require(it in 0..minOf(maximum, MAX_ROWS)) { "matching snapshot row count exceeds its bound" }
        }

    companion object {
        private const val MAX_TEXT_BYTES = 1_024
        private const val MAX_RESERVATION_BYTES = 64 * 1_024
        private const val MAX_ROWS = 1_000_000
        private const val NEW_INPUT = 1
        private const val CANCEL_INPUT = 2
    }
}
