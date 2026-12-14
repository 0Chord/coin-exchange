package com.exchange.core.trading.runtime

import com.exchange.core.common.AssetId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.engine.SubmitOrderPlan
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.matching.result.MatchingResultState
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.admissionCommand
import com.exchange.core.trading.request.execution.TradingExecutionPhase
import com.exchange.core.trading.settlement.OrderSettlementCalculator
import com.exchange.core.trading.settlement.OrderSettlementCandidate
import com.exchange.core.trading.settlement.SettlementExecution
import com.exchange.core.trading.settlement.settlementExecution
import java.time.Instant

internal class AdmissionExecution(
    private val phases: TradingExecution,
    private val settlementCalculator: OrderSettlementCalculator,
) {
    fun execute(
        record: AdmissionRecord,
        first: AdmissionRecord?,
        occurredAt: Instant,
        observer: TradingExecutionObserver,
        admission: OrderAdmissionState,
        engine: MatchingEngine,
        resultState: MatchingResultState,
        completions: MutableMap<Long, TradingCompletion>,
    ): TradingCompletion {
        val admissionSequence = record.sequence
        try {
            check(first === record) { "승인 원본과 처리 대기가 연결되지 않습니다" }
            val original = record.candidate
            val order = original.order
            val command = admissionCommand(order)
            val plan =
                phases.observedExecutionPhase(admissionSequence, TradingExecutionPhase.MATCHING_CANDIDATE, observer) {
                    engine.prepareSubmit(command)
                }
            val reservations =
                phases.observedExecutionPhase(admissionSequence, TradingExecutionPhase.SETTLEMENT_INPUT_VALIDATION, observer) {
                    validateParticipants(admission, completions, record, plan)
                }
            val executions = ArrayList<SettlementExecution>(plan.fills.size)
            val settlement =
                phases.observedExecutionPhase(admissionSequence, TradingExecutionPhase.SETTLEMENT_CANDIDATE, observer) {
                    val balances = participantBalances(admission, reservations, original.market)
                    for (event in plan.events) {
                        if (event is TradeExecuted) executions.add(settlementExecution(event, occurredAt))
                    }
                    settlementCalculator.calculate(order, original.market, executions, reservations, balances)
                }
            val executionId = "EXECUTE:v1:$admissionSequence"
            lateinit var preparedSettlement: PreparedSettlement
            lateinit var completedSettlement: OrderSettlementCandidate
            val registration =
                phases.observedExecutionPhase(admissionSequence, TradingExecutionPhase.RESULT_VALIDATION, observer) {
                    validateJointResult(record, plan, settlement, executions)
                    check(resultState.find(order.marketId, executionId) == null) { "전체 완료 없이 매칭 결과만 존재합니다" }
                    check(engine.lastEngineSequence(order.marketId) == resultState.lastEngineSequence(order.marketId)) {
                        "주문장과 결과 이력의 이전 순번이 다릅니다"
                    }
                    val preparedRegistration =
                        resultState.prepareRegistration(
                            executionId,
                            command,
                            plan.events.size,
                            plan.firstEngineSequence,
                            plan.lastEngineSequence,
                            plan.events,
                        )
                    completedSettlement = settlement.compactForHistory()
                    preparedSettlement = admission.prepareSettlement(settlement)
                    preparedRegistration
                }

            return phases.applyAndComplete(
                admissionSequence,
                observer,
                apply = {
                    admission.applySettlement(preparedSettlement) { engine.apply(plan) }
                    resultState.register(registration)
                },
                complete = { matchingResult ->
                    admission.completePending(record)
                    val completion = TradingCompletion(record, executionId, occurredAt, matchingResult, completedSettlement)
                    completions[admissionSequence] = completion
                    admission.recordCompletion(completion)
                    completion
                },
            )
        } catch (failure: Throwable) {
            phases.block()
            admission.block()
            throw failure
        }
    }

    private fun validateParticipants(
        admission: OrderAdmissionState,
        completions: Map<Long, TradingCompletion>,
        record: AdmissionRecord,
        plan: SubmitOrderPlan,
    ): List<OrderReservation> {
        val original = record.candidate
        val taker = admission.currentReservation(original.order.marketId, original.order.orderId)
        check(taker == original.reservation) { "최초 매칭 전 예약이 최초 승인과 다릅니다" }
        validateAdmittedReservation(record, taker)
        val reservations = ArrayList<OrderReservation>(plan.fills.size + 1)
        reservations.add(taker)
        for (fill in plan.fills) {
            val makerRecord = admission.accepted(original.order.marketId, fill.orderId)
            val maker = admission.currentReservation(original.order.marketId, fill.orderId)
            check(completions[makerRecord.sequence]?.admission === makerRecord) { "maker의 최초 처리가 완료되지 않았습니다" }
            check(makerRecord.candidate.market == original.market) { "maker와 taker의 마켓 정의가 다릅니다" }
            validateAdmittedReservation(makerRecord, maker)
            check(
                maker.userId == fill.userId && maker.side == fill.side && maker.limitPrice == fill.price &&
                    maker.initialQuantity == fill.originalQuantity && maker.remainingQuantity == fill.remainingQuantity,
            ) { "주문장 maker와 현재 예약이 다릅니다" }
            reservations.add(maker)
        }
        if (plan.fills.isEmpty()) {
            settlementCalculator.validateReservation(original.market, taker)
            check(admission.currentBalance(taker.userId, taker.assetId).hold >= taker.remainingAmount) { "현재 hold가 예약보다 작습니다" }
        }
        return reservations
    }

    private fun participantBalances(
        admission: OrderAdmissionState,
        reservations: List<OrderReservation>,
        market: MarketDefinition,
    ): List<Balance> {
        val keys = linkedSetOf<Pair<UserId, AssetId>>()
        for (reservation in reservations) {
            keys.add(reservation.userId to market.baseAssetId)
            keys.add(reservation.userId to market.quoteAssetId)
        }
        return keys.map { admission.currentBalance(it.first, it.second) }
    }

    private fun validateJointResult(
        record: AdmissionRecord,
        plan: SubmitOrderPlan,
        candidate: OrderSettlementCandidate,
        executions: List<SettlementExecution>,
    ) {
        check(candidate.order == record.candidate.order && candidate.market == record.candidate.market)
        check(candidate.settlements.size == executions.size) { "정산 체결과 실제 매칭 개수가 다릅니다" }
        candidate.settlements.forEachIndexed { index, settlement ->
            check(settlement.execution == executions[index]) { "정산 체결과 실제 매칭 순서가 다릅니다" }
        }
        if (executions.isNotEmpty()) {
            val nextReservations =
                if (executions.size > 1) candidate.reservationChanges.associate { it.next.orderId to it.next } else null

            fun nextReservation(orderId: OrderId): OrderReservation {
                if (nextReservations != null) return nextReservations.getValue(orderId)
                for (index in candidate.reservationChanges.lastIndex downTo 0) {
                    val next = candidate.reservationChanges[index].next
                    if (next.orderId == orderId) return next
                }
                return emptyMap<OrderId, OrderReservation>().getValue(orderId)
            }

            plan.fills.forEach {
                check(
                    requireNotNull(nextReservation(it.orderId).remainingQuantity).value ==
                        it.remainingQuantity.value - it.filledQuantity.value,
                ) {
                    "정산 후 maker 잔량이 주문장 후보와 다릅니다"
                }
            }
            val remaining = (plan.events.last() as? OrderEnteredBook)?.remainingQuantity?.value ?: 0L
            check(requireNotNull(nextReservation(record.candidate.order.orderId).remainingQuantity).value == remaining) {
                "정산 후 taker 잔량이 주문장 후보와 다릅니다"
            }
        } else {
            check(candidate.balanceChanges.isEmpty() && candidate.reservationChanges.isEmpty())
        }
        candidate.settlements.forEach {
            val execution = it.execution
            val transaction = it.transaction
            check(transaction.transactionType == LedgerTransactionType.SETTLEMENT)
            check(transaction.ledgerTransactionId == execution.ledgerTransactionId && transaction.occurredAt == execution.occurredAt)
            check(transaction.sourceEventId == "MATCHING:${execution.marketId.value}:${execution.engineSequence}")
            check(
                it.makerPlan.updatedReservation.orderId == execution.makerOrderId &&
                    it.takerPlan.updatedReservation.orderId == execution.takerOrderId,
            )
        }
    }
}
