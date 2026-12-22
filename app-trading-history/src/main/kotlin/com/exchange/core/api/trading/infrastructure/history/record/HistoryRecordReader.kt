package com.exchange.core.api.trading.infrastructure.history.record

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
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementPlan
import com.exchange.core.settlement.BalanceChange
import com.exchange.core.settlement.FillSettlement
import com.exchange.core.settlement.OrderSettlementCandidate
import com.exchange.core.settlement.ReservationChange
import com.exchange.core.settlement.SettlementExecution
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingHistoryValues
import com.exchange.core.trading.policy.PolicyCodec
import java.io.DataInputStream
import java.time.Instant

internal class HistoryRecordReader(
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
            if (version == TradingHistoryCodec.PUBLISHED_TIER_VERSION) {
                FeeTier.of(text()).also { require(it !in FeeTier.entries) }
            } else {
                FeeTier.valueOf(text())
            },
            input.readLong(),
            MakerTakerFeeRates(FeeRate(input.readLong()), FeeRate(input.readLong())),
        )

    fun market(): MarketDefinition {
        val id = MarketId(text())
        val base = AssetId(text())
        val quote = AssetId(text())
        val scale = input.readInt()
        val tick = input.readLong()
        val step = input.readLong()
        val protection = if (version >= 2) input.readInt().also { require(it >= -1) }.takeIf { it >= 0 } else null
        return MarketDefinition(id, base, quote, scale, tick, step, protection, initialRules() ?: OrderRules.fixed(tick))
    }

    private fun initialRules(): OrderRules? {
        if (!TradingHistoryCodec.hasRules(version)) return null
        val size = input.readInt()
        require(size in 1..PolicyCodec.MAX_INITIAL_RULE_BYTES)
        return PolicyCodec.decodeInitialRules(ByteArray(size).also(input::readFully))
    }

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
            expiresAtEpochMillis = if (TradingHistoryCodec.hasExpiry(version)) input.readLong() else null,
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

    fun request() =
        TradingHistoryValues.requestRecord(text(), order(), market(), policy(), text(), time(), result()).also {
            if (TradingHistoryCodec.hasExpiry(version)) {
                check(it.result is AdmissionDecision.Rejected) { "GTD history must describe a rejection" }
            }
        }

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

    fun plan() = OrderFillSettlementPlan(reservation(), amount(), amount(), amount(), AssetId(text()), amount(), AssetId(text()), amount())

    fun settlement() =
        OrderSettlementCandidate.restoreForHistory(
            order(),
            market(),
            list { FillSettlement(execution(), plan(), plan(), transaction()) },
            list { BalanceChange(balance(), balance()) },
            list { ReservationChange(reservation(), reservation()) },
        )

    private fun command(admissionMarket: MarketDefinition): MatchingCommand =
        when (input.readUnsignedByte()) {
            1 -> {
                order().let {
                    val definition =
                        when (it.orderType) {
                            OrderType.LIMIT -> admissionMarket.takeIf { market -> !market.rules.isFixed }
                            OrderType.MARKET -> if (flag()) market() else null
                        }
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
                        definition,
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

    private fun matching(admissionMarket: MarketDefinition) =
        TradingHistoryValues.matchingResult(
            text(),
            command(admissionMarket),
            input.readInt(),
            input.readLong(),
            input.readLong(),
            list(::event),
        )

    fun referencedAdmission(lookup: (Long) -> AdmissionRecord?): AdmissionRecord {
        val sequence = input.readLong()
        check(sequence > 0) { "invalid history admission reference" }
        val rules = initialRules()
        val record = checkNotNull(lookup(sequence)) { "history admission reference is missing" }
        check(record.sequence == sequence) { "history admission reference sequence mismatch" }
        check(
            record.candidate.market.rules
                .takeUnless { it.isFixed } == rules,
        ) { "history admission reference policy mismatch" }
        return record
    }

    fun completion(admission: AdmissionRecord = record()) =
        TradingHistoryValues.completion(admission, text(), time(), matching(admission.candidate.market), settlement())
}
