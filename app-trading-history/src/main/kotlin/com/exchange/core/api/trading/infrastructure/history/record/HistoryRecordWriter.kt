package com.exchange.core.api.trading.infrastructure.history.record

import com.exchange.core.common.Amount
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.matching.result.MatchingCommandResult
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementPlan
import com.exchange.core.settlement.OrderSettlementCandidate
import com.exchange.core.settlement.SettlementExecution
import com.exchange.core.trading.admission.OrderAdmissionCandidate
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.policy.PolicyCodec
import java.io.DataOutputStream
import java.time.Instant

internal class HistoryRecordWriter(
    val out: DataOutputStream,
    private val version: Int,
) {
    private val textBuffer = ByteArray(1_024)

    /** 짝 없는 서로게이트도 보존하기 위해 UTF-16 코드 단위로 기록한다. */
    fun text(value: String) {
        out.writeInt(value.length)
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
        require((value.feeTier !in FeeTier.entries) == (version == TradingHistoryCodec.PUBLISHED_TIER_VERSION))
        text(value.feeTier.name)
        out.writeLong(value.scheduleVersion)
        out.writeLong(value.feeRates.makerFeeRate.partsPerMillion)
        out.writeLong(value.feeRates.takerFeeRate.partsPerMillion)
    }

    fun market(value: MarketDefinition) {
        require(!value.rules.isPublished && value.entryStep == value.quantityStep) { "market records require the initial order rules" }
        text(value.marketId.value)
        text(value.baseAssetId.value)
        text(value.quoteAssetId.value)
        out.writeInt(value.baseAssetScale)
        out.writeLong(value.priceTick)
        out.writeLong(value.quantityStep)
        if (version >= 2) out.writeInt(value.marketOrderProtectionBps ?: -1)
        orderRules(value.rules)
    }

    private fun orderRules(rules: OrderRules) {
        if (!TradingHistoryCodec.hasRules(version)) {
            require(rules.isFixed)
            return
        }
        val bytes = PolicyCodec.encodeInitialRules(rules)
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    fun order(value: OrderAdmissionInput) {
        require((value.expiresAtEpochMillis != null) == TradingHistoryCodec.hasExpiry(version)) {
            "order expiry does not match the history format"
        }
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
            value.expiresAtEpochMillis?.let(out::writeLong)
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

    fun referencedAdmission(value: AdmissionRecord) {
        check(value.sequence > 0) { "history admission sequence must be positive" }
        out.writeLong(value.sequence)
        orderRules(value.candidate.market.rules)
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
        // 지정가 명령은 마켓 정의를 따로 쓰지 않으므로 복원에 쓰는 승인 원본과 같아야 한다.
        val command = value.matchingResult.command
        if (command is SubmitOrderCommand && command.orderType == OrderType.LIMIT) {
            val market = value.admission.candidate.market
            check(command.marketDefinition == market.takeIf { !it.rules.isFixed }) { "limit command differs from admission market" }
        }
        text(value.executionId)
        time(value.occurredAt)
        matching(value.matchingResult)
        settlement(value.settlement)
    }
}
