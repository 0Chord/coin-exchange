package com.exchange.core.api.trading.infrastructure.history

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.opening.OpeningBalanceResult
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.matching.result.MatchingCommandResult
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementPlan
import com.exchange.core.trading.admission.OrderAdmissionCandidate
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryValues
import com.exchange.core.trading.settlement.BalanceChange
import com.exchange.core.trading.settlement.FillSettlement
import com.exchange.core.trading.settlement.OrderSettlementCandidate
import com.exchange.core.trading.settlement.ReservationChange
import com.exchange.core.trading.settlement.SettlementExecution
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.time.Instant
import java.util.Objects
import java.util.zip.CRC32C

/** 버전과 크기 한도가 있는 값을 사용한다. JVM 직렬화나 생성자 우회는 사용하지 않는다. */
internal class TradingHistoryCodec(
    private val maximumValueBytes: Int,
) {
    init {
        require(maximumValueBytes in 1_024..64 * 1_024 * 1_024)
    }

    fun encodeRequest(value: AdmissionRequestRecord): ByteArray = encode(1) { request(value) }

    fun decodeRequest(bytes: ByteArray): AdmissionRequestRecord = decode(bytes, 1) { request() }

    fun encodeReferencedRequest(value: AdmissionRequestRecord): ByteArray =
        encode(7, 1) {
            val accepted = value.result as? AdmissionDecision.Accepted ?: error("referenced request must be accepted")
            val candidate = accepted.record.candidate
            check(accepted.record.sequence > 0)
            check(
                value.order == candidate.order &&
                    value.market == candidate.market &&
                    value.feePolicySnapshot == candidate.feePolicySnapshot,
            )
            check(value.ledgerTransactionId == candidate.reserveTransaction.ledgerTransactionId)
            check(value.occurredAt == candidate.reserveTransaction.occurredAt)
            text(value.requestId)
            out.writeLong(accepted.record.sequence)
        }

    fun decodeStoredRequest(
        bytes: ByteArray,
        admission: (Long) -> AdmissionRecord?,
    ): AdmissionRequestRecord =
        when (frameKind(bytes)) {
            1 -> {
                decodeRequest(bytes)
            }

            7 -> {
                decode(bytes, 7) {
                    val requestId = text()
                    val record = referencedAdmission(admission)
                    val candidate = record.candidate
                    TradingHistoryValues.requestRecord(
                        requestId,
                        candidate.order,
                        candidate.market,
                        candidate.feePolicySnapshot,
                        candidate.reserveTransaction.ledgerTransactionId,
                        candidate.reserveTransaction.occurredAt,
                        AdmissionDecision.Accepted(record),
                    )
                }
            }

            else -> {
                error("unsupported stored request frame")
            }
        }

    fun encodeAdmission(value: AdmissionRecord): ByteArray = encode(2) { record(value) }

    fun decodeAdmission(bytes: ByteArray): AdmissionRecord = decode(bytes, 2) { record() }

    fun encodeCompletion(value: TradingCompletion): ByteArray = encode(3) { completion(value) }

    fun decodeCompletion(bytes: ByteArray): TradingCompletion = decode(bytes, 3) { completion() }

    fun encodeReferencedCompletion(value: TradingCompletion): ByteArray =
        encode(8) {
            check(value.admission.sequence > 0)
            out.writeLong(value.admission.sequence)
            completionDetails(value)
        }

    fun decodeStoredCompletion(
        bytes: ByteArray,
        admission: (Long) -> AdmissionRecord?,
    ): TradingCompletion =
        when (frameKind(bytes)) {
            3 -> decodeCompletion(bytes)
            8 -> decode(bytes, 8) { completion(referencedAdmission(admission)) }
            else -> error("unsupported stored completion frame")
        }

    fun encodePreparation(value: BalancePreparationRecord): ByteArray = encode(4, 1) { preparation(value) }

    fun decodePreparation(bytes: ByteArray): BalancePreparationRecord = decode(bytes, 4) { preparation() }

    fun encodeReservation(value: OrderReservation): ByteArray =
        encode(5, if (value.orderType == OrderType.LIMIT) 1 else VERSION) { reservation(value) }

    fun decodeReservation(bytes: ByteArray): OrderReservation = decode(bytes, 5) { reservation() }

    fun encodeTransaction(value: LedgerTransaction): ByteArray = encode(6, 1) { transaction(value) }

    fun decodeTransaction(bytes: ByteArray): LedgerTransaction = decode(bytes, 6) { transaction() }

    private fun frameKind(bytes: ByteArray): Int {
        check(bytes.size in FRAME_BYTES..maximumValueBytes) { "invalid history value length" }
        // 선택한 decoder도 magic·버전·전체 payload 길이·CRC를 검증한다.
        return DataInputStream(ByteArrayInputStream(bytes, 8, Int.SIZE_BYTES)).readInt()
    }

    private fun encode(
        kind: Int,
        version: Int = VERSION,
        write: Writer.() -> Unit,
    ): ByteArray {
        val frame = FrameBuffer(maximumValueBytes)
        Writer(DataOutputStream(frame), version).write()
        return frame.finish(kind, version)
    }

    /** 인코딩마다 버퍼를 따로 소유한다. 헤더 자리를 남겨 두고 완성된 frame만 복사한다. */
    private class FrameBuffer(
        maximumValueBytes: Int,
    ) : OutputStream() {
        private val maximumBodyEnd = maximumValueBytes - Int.SIZE_BYTES
        private var bytes = ByteArray(minOf(maximumBodyEnd, 1_024))
        private var position = HEADER_BYTES

        override fun write(value: Int) {
            reserve(1)
            bytes[position++] = value.toByte()
        }

        override fun write(
            value: ByteArray,
            offset: Int,
            length: Int,
        ) {
            Objects.checkFromIndexSize(offset, length, value.size)
            reserve(length)
            value.copyInto(bytes, position, offset, offset + length)
            position += length
        }

        private fun reserve(length: Int) {
            check(length <= maximumBodyEnd - position) { "history value exceeds its byte limit" }
            val required = position + length
            if (required > bytes.size) {
                bytes = bytes.copyOf(minOf(maximumBodyEnd, maxOf(required, bytes.size * 2)))
            }
        }

        fun finish(
            kind: Int,
            version: Int,
        ): ByteArray {
            val bodyLength = position - HEADER_BYTES
            val checksum = CRC32C().apply { update(bytes, HEADER_BYTES, bodyLength) }.value.toInt()
            val frame = bytes.copyOf(position + Int.SIZE_BYTES)
            putInt(frame, 0, MAGIC)
            putInt(frame, 4, version)
            putInt(frame, 8, kind)
            putInt(frame, 12, bodyLength)
            putInt(frame, position, checksum)
            return frame
        }

        private fun putInt(
            target: ByteArray,
            offset: Int,
            value: Int,
        ) {
            target[offset] = (value ushr 24).toByte()
            target[offset + 1] = (value ushr 16).toByte()
            target[offset + 2] = (value ushr 8).toByte()
            target[offset + 3] = value.toByte()
        }
    }

    private fun <T> decode(
        bytes: ByteArray,
        kind: Int,
        read: Reader.() -> T,
    ): T {
        check(bytes.size in FRAME_BYTES..maximumValueBytes) { "invalid history value length" }
        try {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            check(input.readInt() == MAGIC) { "unsupported history frame" }
            val version = input.readInt()
            check(version in 1..VERSION && input.readInt() == kind) { "unsupported history frame" }
            if (kind == 4 || kind == 6 || kind == 7) check(version == 1) { "unsupported history frame version for its kind" }
            val length = input.readInt()
            check(length == bytes.size - FRAME_BYTES) { "invalid history payload length" }
            val crc = CRC32C().apply { update(bytes, HEADER_BYTES, length) }.value.toInt()
            input.skipNBytes(length.toLong())
            check(input.readInt() == crc) { "history payload checksum mismatch" }
            val body = ByteArrayInputStream(bytes, HEADER_BYTES, length)
            val result = Reader(DataInputStream(body), version).read()
            check(body.available() == 0) { "history payload has trailing fields" }
            return result
        } catch (error: Exception) {
            throw IllegalStateException("invalid trading history value", error)
        }
    }

    private class Writer(
        val out: DataOutputStream,
        private val version: Int,
    ) {
        private val textBuffer = ByteArray(1_024)

        fun text(value: String) {
            out.writeInt(value.length)
            // 짝이 없는 서로게이트가 포함된 도메인 입력까지 모든 UTF-16 코드 단위를 보존한다.
            // 일괄 쓰기도 인코딩한 바이트마다가 아니라 청크마다 값의 크기 한도를 한 번 검사한다.
            var offset = 0
            while (offset < value.length) {
                val count = minOf(value.length - offset, textBuffer.size / Char.SIZE_BYTES)
                for (index in 0 until count) {
                    val code = value[offset + index].code
                    textBuffer[index * 2] = (code ushr 8).toByte()
                    textBuffer[index * 2 + 1] = code.toByte()
                }
                out.write(textBuffer, 0, count * Char.SIZE_BYTES)
                offset += count
            }
        }

        fun enum(value: Enum<*>) = text(value.name)

        fun time(value: Instant) {
            out.writeLong(value.epochSecond)
            out.writeInt(value.nano)
        }

        fun <T> list(
            values: List<T>,
            write: (T) -> Unit,
        ) {
            out.writeInt(values.size)
            values.forEach(write)
        }

        fun amount(value: Amount) = out.writeLong(value.value)

        fun balance(value: Balance) {
            text(value.userId.value)
            text(value.assetId.value)
            amount(value.available)
            amount(value.hold)
        }

        fun policy(value: TradingFeePolicySnapshot) {
            enum(value.productType)
            enum(value.feeTier)
            out.writeLong(value.scheduleVersion)
            out.writeLong(value.feeRates.makerFeeRate.partsPerMillion)
            out.writeLong(value.feeRates.takerFeeRate.partsPerMillion)
        }

        fun market(value: MarketDefinition) {
            text(value.marketId.value)
            text(value.baseAssetId.value)
            text(value.quoteAssetId.value)
            out.writeInt(value.baseAssetScale)
            out.writeLong(value.priceTick)
            out.writeLong(value.quantityStep)
            if (version >= 2) out.writeInt(value.marketOrderProtectionBps ?: -1)
        }

        fun order(value: OrderAdmissionInput) {
            text(value.marketId.value)
            text(value.orderId.value)
            text(value.userId.value)
            enum(value.side)
            enum(value.orderType)
            enum(value.timeInForce)
            if (version >= 2) {
                nullableLong(value.price?.value)
                nullableLong(value.quantity?.value)
                nullableLong(value.quoteBudget?.value)
            } else {
                out.writeLong(requireNotNull(value.price).value)
                out.writeLong(requireNotNull(value.quantity).value)
            }
        }

        fun nullableLong(value: Long?) {
            out.writeBoolean(value != null)
            if (value != null) out.writeLong(value)
        }

        fun reservation(value: OrderReservation) {
            text(value.marketId.value)
            text(value.orderId.value)
            text(value.userId.value)
            enum(value.side)
            text(value.assetId.value)
            if (version >= 2) {
                nullableLong(value.limitPrice?.value)
                nullableLong(value.initialQuantity?.value)
                nullableLong(value.remainingQuantity?.value)
            } else {
                require(value.orderType == OrderType.LIMIT) { "legacy history cannot store a market reservation" }
                out.writeLong(requireNotNull(value.limitPrice).value)
                out.writeLong(requireNotNull(value.initialQuantity).value)
                out.writeLong(requireNotNull(value.remainingQuantity).value)
            }
            amount(value.reservedAmount)
            amount(value.remainingAmount)
            policy(value.feePolicySnapshot)
            amount(value.initialFeeReserveAmount)
            amount(value.remainingFeeReserveAmount)
            enum(value.status)
            out.writeLong(value.feeRemainder.numerator)
            out.writeBoolean(value.releasedAmount != null)
            value.releasedAmount?.let(::amount)
            if (version >= 2) {
                enum(value.orderType)
                nullableLong(value.quoteBudget?.value)
            }
        }

        fun transaction(value: LedgerTransaction) {
            text(value.ledgerTransactionId)
            text(value.sourceEventId)
            enum(value.transactionType)
            time(value.occurredAt)
            list(value.postings) {
                text(it.accountId)
                text(it.assetId.value)
                enum(it.side)
                amount(it.amount)
            }
        }

        fun candidate(value: OrderAdmissionCandidate) {
            order(value.order)
            market(value.market)
            policy(value.feePolicySnapshot)
            balance(value.previousBalance)
            balance(value.nextBalance)
            reservation(value.reservation)
            transaction(value.reserveTransaction)
        }

        fun record(value: AdmissionRecord) {
            check(value.sequence > 0) { "history admission sequence must be positive" }
            out.writeLong(value.sequence)
            candidate(value.candidate)
        }

        fun result(value: AdmissionDecision) {
            when (value) {
                is AdmissionDecision.Accepted -> {
                    out.writeByte(1)
                    record(value.record)
                }

                is AdmissionDecision.Rejected -> {
                    out.writeByte(2)
                    enum(value.reason)
                    out.writeBoolean(value.insufficientBalance != null)
                    value.insufficientBalance?.let {
                        text(it.assetId.value)
                        amount(it.available)
                        amount(it.required)
                        amount(it.shortfall)
                    }
                }
            }
        }

        fun request(value: AdmissionRequestRecord) {
            text(value.requestId)
            order(value.order)
            market(value.market)
            policy(value.feePolicySnapshot)
            text(value.ledgerTransactionId)
            time(value.occurredAt)
            result(value.result)
        }

        fun preparation(value: BalancePreparationRecord) {
            val original = value.result
            text(original.opening.preparationId)
            text(original.opening.userId.value)
            text(original.opening.assetId.value)
            amount(original.opening.amount)
            text(original.ledgerTransactionId)
            time(original.occurredAt)
            out.writeBoolean(original.alreadyPrepared)
            transaction(value.transaction)
        }

        fun execution(value: SettlementExecution) {
            text(value.marketId.value)
            out.writeLong(value.engineSequence)
            text(value.makerOrderId.value)
            text(value.takerOrderId.value)
            text(value.makerUserId.value)
            text(value.takerUserId.value)
            enum(value.side)
            out.writeLong(value.price.value)
            out.writeLong(value.quantity.value)
            text(value.ledgerTransactionId)
            time(value.occurredAt)
        }

        fun plan(value: OrderFillSettlementPlan) {
            reservation(value.updatedReservation)
            amount(value.reservedAmountToReduce)
            amount(value.holdAmountToConsume)
            amount(value.holdAmountToRelease)
            text(value.creditAssetId.value)
            amount(value.creditAmount)
            text(value.feeAssetId.value)
            amount(value.actualFeeAmount)
        }

        fun settlement(value: OrderSettlementCandidate) {
            order(value.order)
            market(value.market)
            list(value.settlements) {
                execution(it.execution)
                plan(it.makerPlan)
                plan(it.takerPlan)
                transaction(it.transaction)
            }
            list(value.balanceChanges) {
                balance(it.previous)
                balance(it.next)
            }
            list(value.reservationChanges) {
                reservation(it.previous)
                reservation(it.next)
            }
        }

        fun command(value: MatchingCommand) {
            when (value) {
                is SubmitOrderCommand -> {
                    out.writeByte(1)
                    order(
                        OrderAdmissionInput(
                            value.marketId,
                            value.orderId,
                            value.userId,
                            value.side,
                            value.orderType,
                            value.timeInForce,
                            value.price,
                            value.quantity,
                            value.quoteBudget,
                        ),
                    )
                    if (value.orderType == OrderType.MARKET) {
                        out.writeBoolean(value.marketDefinition != null)
                        value.marketDefinition?.let(::market)
                        nullableLong(value.takerFeePartsPerMillion)
                    }
                }

                is CancelOrderCommand -> {
                    out.writeByte(2)
                    text(value.marketId.value)
                    text(value.orderId.value)
                    text(value.userId.value)
                }
            }
        }

        fun event(value: MatchingEvent) {
            out.writeByte(
                when (value) {
                    is TradeExecuted -> 1
                    is OrderEnteredBook -> 2
                    is OrderCancelled -> 3
                    is OrderCancelRejected -> 4
                    is MarketOrderTerminated -> 5
                    is LimitIocTerminated -> 6
                    is LimitFokTerminated -> 7
                },
            )
            text(value.marketId.value)
            out.writeLong(value.engineSequence)
            when (value) {
                is TradeExecuted -> {
                    text(value.makerOrderId.value)
                    text(value.takerOrderId.value)
                    text(value.makerUserId.value)
                    text(value.takerUserId.value)
                    enum(value.side)
                    out.writeLong(value.price.value)
                    out.writeLong(value.quantity.value)
                }

                is OrderEnteredBook -> {
                    text(value.orderId.value)
                    text(value.userId.value)
                    enum(value.side)
                    out.writeLong(value.price.value)
                    out.writeLong(value.remainingQuantity.value)
                }

                is OrderCancelled -> {
                    text(value.orderId.value)
                    text(value.userId.value)
                    out.writeLong(value.remainingQuantity.value)
                }

                is OrderCancelRejected -> {
                    text(value.orderId.value)
                    text(value.userId.value)
                    text(value.reason)
                }

                is LimitOrderTerminated -> {
                    text(value.orderId.value)
                    out.writeLong(value.filledQuantity.value)
                    out.writeLong(value.cancelledQuantity.value)
                }

                is MarketOrderTerminated -> {
                    text(value.orderId.value)
                    text(value.userId.value)
                    enum(value.side)
                    enum(value.reason)
                    out.writeLong(value.executedQuantity.value)
                    amount(value.executedQuoteAmount)
                    amount(value.actualFee)
                    nullableLong(value.remainingQuantity?.value)
                    nullableLong(value.unusedQuoteBudget?.value)
                    nullableLong(value.referencePrice?.value)
                }
            }
        }

        fun matching(value: MatchingCommandResult) {
            text(value.commandId)
            command(value.command)
            out.writeInt(value.expectedEventCount)
            out.writeLong(value.firstEngineSequence)
            out.writeLong(value.lastEngineSequence)
            list(value.events, ::event)
        }

        fun completion(value: TradingCompletion) {
            record(value.admission)
            completionDetails(value)
        }

        fun completionDetails(value: TradingCompletion) {
            text(value.executionId)
            time(value.occurredAt)
            matching(value.matchingResult)
            settlement(value.settlement)
        }
    }

    private class Reader(
        val input: DataInputStream,
        private val version: Int,
    ) {
        fun text(): String {
            val count = input.readInt()
            check(count >= 0 && count <= input.available() / Char.SIZE_BYTES) { "invalid history string length" }
            return CharArray(count) { input.readChar() }.concatToString()
        }

        inline fun <reified T : Enum<T>> enum(): T = enumValueOf(text())

        fun time(): Instant {
            val seconds = input.readLong()
            val nanos = input.readInt()
            check(nanos in 0..999_999_999) { "invalid history instant nanos" }
            return Instant.ofEpochSecond(seconds, nanos.toLong())
        }

        fun flag(): Boolean =
            when (input.readUnsignedByte()) {
                0 -> false
                1 -> true
                else -> error("invalid history flag")
            }

        fun <T> list(read: () -> T): List<T> {
            val count = input.readInt()
            check(count >= 0 && count <= input.available()) { "invalid history list length" }
            val values = ArrayList<T>(minOf(count, 16))
            repeat(count) { values.add(read()) }
            return values
        }

        fun amount() = Amount(input.readLong())

        fun balance() = Balance(UserId(text()), AssetId(text()), amount(), amount())

        fun policy() =
            TradingFeePolicySnapshot(
                enum<FeeProductType>(),
                enum<FeeTier>(),
                input.readLong(),
                MakerTakerFeeRates(FeeRate(input.readLong()), FeeRate(input.readLong())),
            )

        fun market() =
            MarketDefinition(
                MarketId(text()),
                AssetId(text()),
                AssetId(text()),
                input.readInt(),
                input.readLong(),
                input.readLong(),
                if (version >= 2) input.readInt().also { require(it >= -1) }.takeIf { it >= 0 } else null,
            )

        fun nullableLong(): Long? = if (flag()) input.readLong() else null

        fun order() =
            OrderAdmissionInput(
                MarketId(text()),
                OrderId(text()),
                UserId(text()),
                enum<Side>(),
                enum<OrderType>(),
                enum<TimeInForce>(),
                if (version >= 2) nullableLong()?.let(::Price) else Price(input.readLong()),
                if (version >= 2) nullableLong()?.let(::Quantity) else Quantity(input.readLong()),
                if (version >= 2) nullableLong()?.let(::Amount) else null,
            )

        fun reservation() =
            OrderReservation.restore(
                MarketId(text()),
                OrderId(text()),
                UserId(text()),
                enum<Side>(),
                AssetId(text()),
                if (version >= 2) nullableLong()?.let(::Price) else Price(input.readLong()),
                if (version >= 2) nullableLong()?.let(::Quantity) else Quantity(input.readLong()),
                if (version >= 2) nullableLong()?.let(::Quantity) else Quantity(input.readLong()),
                amount(),
                amount(),
                policy(),
                amount(),
                amount(),
                enum<OrderReservationStatus>(),
                FeeRemainder(input.readLong()),
                if (flag()) amount() else null,
                if (version >= 2) enum<OrderType>() else OrderType.LIMIT,
                if (version >= 2) nullableLong()?.let(::Amount) else null,
            )

        fun transaction() =
            LedgerTransaction(
                text(),
                text(),
                enum<LedgerTransactionType>(),
                time(),
                list {
                    LedgerPosting(text(), AssetId(text()), enum<LedgerPostingSide>(), amount())
                },
            )

        fun candidate() =
            TradingHistoryValues.admissionCandidate(order(), market(), policy(), balance(), balance(), reservation(), transaction())

        fun record() = TradingHistoryValues.admissionRecord(input.readLong(), candidate())

        fun result(): AdmissionDecision =
            when (input.readUnsignedByte()) {
                1 -> {
                    AdmissionDecision.Accepted(record())
                }

                2 -> {
                    AdmissionDecision.Rejected(
                        enum<OrderAdmissionResult.Reason>(),
                        if (flag()) OrderAdmissionResult.InsufficientBalance(AssetId(text()), amount(), amount(), amount()) else null,
                    )
                }

                else -> {
                    error("unknown admission result")
                }
            }

        fun request() = TradingHistoryValues.requestRecord(text(), order(), market(), policy(), text(), time(), result())

        fun preparation(): BalancePreparationRecord {
            val result = OpeningBalanceResult(OpeningBalance(text(), UserId(text()), AssetId(text()), amount()), text(), time(), flag())
            return TradingHistoryValues.preparationRecord(result, transaction())
        }

        fun execution() =
            SettlementExecution(
                MarketId(text()),
                input.readLong(),
                OrderId(text()),
                OrderId(text()),
                UserId(text()),
                UserId(text()),
                enum<Side>(),
                Price(input.readLong()),
                Quantity(input.readLong()),
                text(),
                time(),
            )

        fun plan() =
            OrderFillSettlementPlan(reservation(), amount(), amount(), amount(), AssetId(text()), amount(), AssetId(text()), amount())

        fun settlement() =
            TradingHistoryValues.settlementCandidate(
                order(),
                market(),
                list { FillSettlement(execution(), plan(), plan(), transaction()) },
                list { BalanceChange(balance(), balance()) },
                list { ReservationChange(reservation(), reservation()) },
            )

        fun command(): MatchingCommand =
            when (input.readUnsignedByte()) {
                1 -> {
                    order().let {
                        SubmitOrderCommand(
                            it.marketId,
                            it.orderId,
                            it.userId,
                            it.side,
                            it.orderType,
                            it.timeInForce,
                            it.price,
                            it.quantity,
                            it.quoteBudget,
                            if (it.orderType == OrderType.MARKET && flag()) market() else null,
                            if (it.orderType == OrderType.MARKET) nullableLong() else null,
                        )
                    }
                }

                2 -> {
                    CancelOrderCommand(MarketId(text()), OrderId(text()), UserId(text()))
                }

                else -> {
                    error("unknown matching command")
                }
            }

        fun event(): MatchingEvent {
            val kind = input.readUnsignedByte()
            val market = MarketId(text())
            val sequence = input.readLong()
            return when (kind) {
                1 -> {
                    TradeExecuted(
                        market,
                        sequence,
                        OrderId(text()),
                        OrderId(text()),
                        UserId(text()),
                        UserId(text()),
                        enum<Side>(),
                        Price(input.readLong()),
                        Quantity(input.readLong()),
                    )
                }

                2 -> {
                    OrderEnteredBook(
                        market,
                        sequence,
                        OrderId(text()),
                        UserId(text()),
                        enum<Side>(),
                        Price(input.readLong()),
                        Quantity(input.readLong()),
                    )
                }

                3 -> {
                    OrderCancelled(market, sequence, OrderId(text()), UserId(text()), Quantity(input.readLong()))
                }

                4 -> {
                    OrderCancelRejected(market, sequence, OrderId(text()), UserId(text()), text())
                }

                5 -> {
                    check(version >= 2) { "market termination in legacy history" }
                    MarketOrderTerminated(
                        market,
                        sequence,
                        OrderId(text()),
                        UserId(text()),
                        enum<Side>(),
                        enum<MarketOrderTerminationReason>(),
                        Quantity(input.readLong()),
                        amount(),
                        amount(),
                        nullableLong()?.let(::Quantity),
                        nullableLong()?.let(::Amount),
                        nullableLong()?.let(::Price),
                    )
                }

                6, 7 -> {
                    check(version >= 2) { "limit termination in legacy history" }
                    val orderId = OrderId(text())
                    val filled = Quantity(input.readLong())
                    val cancelled = Quantity(input.readLong())
                    if (kind == 7) {
                        LimitFokTerminated(market, sequence, orderId, filled, cancelled)
                    } else {
                        LimitIocTerminated(market, sequence, orderId, filled, cancelled)
                    }
                }

                else -> {
                    error("unknown matching event")
                }
            }
        }

        fun matching() =
            TradingHistoryValues.matchingResult(text(), command(), input.readInt(), input.readLong(), input.readLong(), list(::event))

        fun referencedAdmission(lookup: (Long) -> AdmissionRecord?): AdmissionRecord {
            val sequence = input.readLong()
            check(sequence > 0) { "invalid history admission reference" }
            val record = checkNotNull(lookup(sequence)) { "history admission reference is missing" }
            check(record.sequence == sequence) { "history admission reference sequence mismatch" }
            return record
        }

        fun completion(admission: AdmissionRecord = record()) =
            TradingHistoryValues.completion(admission, text(), time(), matching(), settlement())
    }

    private companion object {
        const val MAGIC = 0x54484831
        const val VERSION = 2
        const val HEADER_BYTES = 16
        const val FRAME_BYTES = HEADER_BYTES + Int.SIZE_BYTES
    }
}
