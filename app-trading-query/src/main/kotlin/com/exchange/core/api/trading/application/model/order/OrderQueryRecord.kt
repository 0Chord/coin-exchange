package com.exchange.core.api.trading.application.model.order

import com.exchange.core.api.trading.application.model.requireOrderQueryText
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.ClusterLineage

/** 원본의 완결된 상태를 받는다. 조회 계층에서 체결 수량이나 금액을 추정하지 않는다. */
data class OrderQueryRecord(
    val fundsLineage: ClusterLineage,
    val marketId: String,
    val userId: String,
    val side: Side,
    val orderType: OrderType,
    val timeInForce: TimeInForce,
    val price: Long?,
    val initialQuantity: Long?,
    val admissionSequence: Long,
    val marketAdmissionSequence: Long,
    val filledQuantity: Long,
    val remainingQuantity: Long?,
    val cancelledQuantity: Long,
    val notExecutedQuantity: Long,
    val state: OrderQueryOrderState,
    val resultStream: MatchingResultStream? = null,
    val lastAffectedResultSequence: Long? = null,
    val financialThrough: Long? = null,
    val quoteBudget: Long? = null,
    val executedQuoteAmount: Long? = null,
    val actualFee: Long? = null,
    val unusedQuoteBudget: Long? = null,
    val terminationReason: MarketOrderTerminationReason? = null,
    val referencePrice: Long? = null,
    val expiresAtEpochMillis: Long? = null,
    val policy: OrderPolicyEvidence? = null,
) {
    val orderId: String get() = TradingIdentifiers.order(fundsLineage, admissionSequence).value

    val financialStatus: OrderQueryFinancialStatus
        get() =
            if (lastAffectedResultSequence != null && financialThrough != null && financialThrough >= lastAffectedResultSequence) {
                OrderQueryFinancialStatus.APPLIED
            } else {
                OrderQueryFinancialStatus.PENDING
            }

    val pendingReason: OrderQueryPendingReason?
        get() =
            if (financialStatus == OrderQueryFinancialStatus.APPLIED) {
                null
            } else {
                when (state) {
                    OrderQueryOrderState.MATCHING_PENDING -> {
                        OrderQueryPendingReason.MATCHING
                    }

                    OrderQueryOrderState.RESTING -> {
                        OrderQueryPendingReason.RESULT_PROCESSING
                    }

                    OrderQueryOrderState.PARTIALLY_FILLED, OrderQueryOrderState.FILLED -> {
                        OrderQueryPendingReason.SETTLEMENT
                    }

                    OrderQueryOrderState.CANCELLED, OrderQueryOrderState.NOT_EXECUTED, OrderQueryOrderState.EXPIRED -> {
                        OrderQueryPendingReason.RELEASE
                    }

                    OrderQueryOrderState.TERMINATED -> {
                        if ((unusedQuoteBudget ?: cancelledQuantity) >
                            0L
                        ) {
                            OrderQueryPendingReason.RELEASE
                        } else {
                            OrderQueryPendingReason.SETTLEMENT
                        }
                    }
                }
            }

    init {
        requireOrderQueryText(marketId)
        requireOrderQueryText(userId)
        require(admissionSequence > 0 && marketAdmissionSequence > 0)
        require((timeInForce == TimeInForce.GTD) == (expiresAtEpochMillis != null))
        require(expiresAtEpochMillis == null || expiresAtEpochMillis > 0)
        require(state != OrderQueryOrderState.EXPIRED || timeInForce == TimeInForce.GTD)
        if (orderType == OrderType.LIMIT) {
            require(price != null && price > 0 && initialQuantity != null && initialQuantity > 0)
            if (timeInForce == TimeInForce.IOC || timeInForce == TimeInForce.FOK) {
                require(
                    state == OrderQueryOrderState.MATCHING_PENDING || state == OrderQueryOrderState.FILLED ||
                        state == OrderQueryOrderState.TERMINATED || state == OrderQueryOrderState.NOT_EXECUTED,
                ) { "immediate limit orders cannot rest or use a user cancellation state" }
            } else {
                require(timeInForce == TimeInForce.GTC || timeInForce == TimeInForce.GTD) { "unsupported limit order condition" }
            }
            require(quoteBudget == null && executedQuoteAmount == null && actualFee == null && unusedQuoteBudget == null)
            require(terminationReason == null && referencePrice == null)
        } else {
            require(price == null && timeInForce == TimeInForce.IOC) { "market queries require IOC and no limit price" }
            if (side == Side.BUY) {
                require(initialQuantity == null && remainingQuantity == null)
                require(quoteBudget != null && quoteBudget > 0)
            } else {
                require(initialQuantity != null && initialQuantity > 0 && quoteBudget == null && unusedQuoteBudget == null)
            }
            requireMarketFacts()
        }
        require(filledQuantity >= 0 && cancelledQuantity >= 0 && notExecutedQuantity >= 0)
        require(remainingQuantity == null || remainingQuantity >= 0)
        requireQuantities()
        if (state == OrderQueryOrderState.MATCHING_PENDING) {
            require(resultStream == null && lastAffectedResultSequence == null && financialThrough == null)
        } else {
            require(resultStream != null && lastAffectedResultSequence != null && lastAffectedResultSequence > 0)
            require(financialThrough != null && financialThrough >= 0)
            require(resultStream.fundsLineage == fundsLineage && resultStream.marketId.value == marketId)
        }
    }

    /** 이미 확인한 사실을 되돌리거나 서로 다른 결과 stream 위치를 비교하지 않는다. */
    fun requireSuccessorOf(previous: OrderQueryRecord) {
        require(
            fundsLineage == previous.fundsLineage && marketId == previous.marketId && userId == previous.userId &&
                side == previous.side && orderType == previous.orderType && timeInForce == previous.timeInForce &&
                price == previous.price && initialQuantity == previous.initialQuantity && quoteBudget == previous.quoteBudget &&
                admissionSequence == previous.admissionSequence && marketAdmissionSequence == previous.marketAdmissionSequence &&
                expiresAtEpochMillis == previous.expiresAtEpochMillis && policy == previous.policy,
        ) { "immutable order origin changed" }
        require(filledQuantity >= previous.filledQuantity && cancelledQuantity >= previous.cancelledQuantity)
        require(notExecutedQuantity >= previous.notExecutedQuantity)
        require(allowedSuccessor(previous.state, state)) { "order state regressed" }
        previous.resultStream?.let {
            require(resultStream == it) { "matching result stream changed" }
            require(lastAffectedResultSequence!! >= previous.lastAffectedResultSequence!!)
            require(financialThrough!! >= previous.financialThrough!!)
            if (lastAffectedResultSequence == previous.lastAffectedResultSequence) {
                require(
                    state == previous.state && filledQuantity == previous.filledQuantity &&
                        remainingQuantity == previous.remainingQuantity && cancelledQuantity == previous.cancelledQuantity &&
                        notExecutedQuantity == previous.notExecutedQuantity && executedQuoteAmount == previous.executedQuoteAmount &&
                        actualFee == previous.actualFee && unusedQuoteBudget == previous.unusedQuoteBudget &&
                        terminationReason == previous.terminationReason && referencePrice == previous.referencePrice,
                ) { "the same matching result changed order facts" }
            }
            if (previous.state in TERMINAL_STATES) {
                require(lastAffectedResultSequence == previous.lastAffectedResultSequence) { "terminal matching result changed" }
            }
        }
    }

    private fun requireQuantities() {
        if (orderType == OrderType.MARKET && side == Side.BUY) {
            require(cancelledQuantity == 0L && notExecutedQuantity == 0L)
            require(
                state in setOf(OrderQueryOrderState.MATCHING_PENDING, OrderQueryOrderState.TERMINATED, OrderQueryOrderState.NOT_EXECUTED),
            )
            require(state == OrderQueryOrderState.TERMINATED || filledQuantity == 0L)
            return
        }
        val requestedQuantity = requireNotNull(initialQuantity)
        val valid =
            when (state) {
                OrderQueryOrderState.MATCHING_PENDING -> {
                    filledQuantity == 0L && remainingQuantity == null && cancelledQuantity == 0L && notExecutedQuantity == 0L
                }

                OrderQueryOrderState.RESTING -> {
                    filledQuantity == 0L && remainingQuantity == requestedQuantity && cancelledQuantity == 0L && notExecutedQuantity == 0L
                }

                OrderQueryOrderState.PARTIALLY_FILLED -> {
                    filledQuantity in 1 until requestedQuantity && remainingQuantity == requestedQuantity - filledQuantity &&
                        cancelledQuantity == 0L && notExecutedQuantity == 0L
                }

                OrderQueryOrderState.FILLED -> {
                    filledQuantity == requestedQuantity && remainingQuantity == 0L && cancelledQuantity == 0L && notExecutedQuantity == 0L
                }

                OrderQueryOrderState.CANCELLED, OrderQueryOrderState.EXPIRED -> {
                    filledQuantity < requestedQuantity && cancelledQuantity == requestedQuantity - filledQuantity &&
                        remainingQuantity == 0L && notExecutedQuantity == 0L
                }

                OrderQueryOrderState.NOT_EXECUTED -> {
                    filledQuantity == 0L && remainingQuantity == 0L && cancelledQuantity == 0L && notExecutedQuantity == requestedQuantity
                }

                OrderQueryOrderState.TERMINATED -> {
                    val validFill =
                        when (timeInForce) {
                            TimeInForce.IOC -> filledQuantity < requestedQuantity
                            TimeInForce.FOK -> filledQuantity == 0L
                            TimeInForce.GTC, TimeInForce.GTD -> false
                        }
                    validFill && remainingQuantity == 0L &&
                        cancelledQuantity == requestedQuantity - filledQuantity && notExecutedQuantity == 0L
                }
            }
        require(valid) { "order quantities contradict its state" }
    }

    private fun requireMarketFacts() {
        when (state) {
            OrderQueryOrderState.MATCHING_PENDING -> {
                require(executedQuoteAmount == null && actualFee == null && unusedQuoteBudget == null)
                require(terminationReason == null && referencePrice == null)
            }

            OrderQueryOrderState.NOT_EXECUTED -> {
                require(executedQuoteAmount == 0L && actualFee == 0L && terminationReason == null && referencePrice == null)
                if (side == Side.BUY) require(unusedQuoteBudget == quoteBudget)
            }

            OrderQueryOrderState.FILLED, OrderQueryOrderState.TERMINATED -> {
                require(executedQuoteAmount != null && executedQuoteAmount >= 0 && actualFee != null && actualFee >= 0)
                require(terminationReason != null)
                require((filledQuantity == 0L) == (executedQuoteAmount == 0L))
                require(actualFee <= executedQuoteAmount)
                require(referencePrice == null || referencePrice > 0)
                require(referencePrice != null || (terminationReason == MarketOrderTerminationReason.NO_LIQUIDITY && filledQuantity == 0L))
                if (terminationReason == MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE) {
                    require(side == Side.SELL && state == OrderQueryOrderState.TERMINATED && filledQuantity == 0L)
                }
                if (side == Side.BUY) {
                    require(state == OrderQueryOrderState.TERMINATED && terminationReason != MarketOrderTerminationReason.QUANTITY_FILLED)
                    val budget = requireNotNull(quoteBudget)
                    require(executedQuoteAmount <= budget && actualFee <= budget - executedQuoteAmount)
                    require(unusedQuoteBudget == budget - executedQuoteAmount - actualFee)
                } else {
                    require((state == OrderQueryOrderState.FILLED) == (terminationReason == MarketOrderTerminationReason.QUANTITY_FILLED))
                    require(terminationReason != MarketOrderTerminationReason.BUDGET_EXHAUSTED)
                }
            }

            else -> {
                throw IllegalArgumentException("market orders cannot rest or use a user cancellation state")
            }
        }
    }

    private fun allowedSuccessor(
        previous: OrderQueryOrderState,
        next: OrderQueryOrderState,
    ): Boolean =
        when (previous) {
            OrderQueryOrderState.MATCHING_PENDING -> true

            OrderQueryOrderState.RESTING -> next in RESTING_SUCCESSORS

            OrderQueryOrderState.PARTIALLY_FILLED -> next in PARTIAL_SUCCESSORS

            OrderQueryOrderState.FILLED, OrderQueryOrderState.CANCELLED, OrderQueryOrderState.NOT_EXECUTED,
            OrderQueryOrderState.TERMINATED, OrderQueryOrderState.EXPIRED,
            -> next == previous
        }

    private companion object {
        val TERMINAL_STATES =
            setOf(
                OrderQueryOrderState.FILLED,
                OrderQueryOrderState.CANCELLED,
                OrderQueryOrderState.NOT_EXECUTED,
                OrderQueryOrderState.TERMINATED,
                OrderQueryOrderState.EXPIRED,
            )
        val RESTING_SUCCESSORS =
            setOf(
                OrderQueryOrderState.RESTING,
                OrderQueryOrderState.PARTIALLY_FILLED,
                OrderQueryOrderState.FILLED,
                OrderQueryOrderState.CANCELLED,
                OrderQueryOrderState.EXPIRED,
            )
        val PARTIAL_SUCCESSORS =
            setOf(
                OrderQueryOrderState.PARTIALLY_FILLED,
                OrderQueryOrderState.FILLED,
                OrderQueryOrderState.CANCELLED,
                OrderQueryOrderState.EXPIRED,
            )
    }
}
