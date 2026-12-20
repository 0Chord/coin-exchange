package com.exchange.core.trading.runtime

import com.exchange.core.common.Quantity
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.engine.SubmitOrderPlan
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.settlement.InitialReservationValidationFailure
import com.exchange.core.settlement.NoFills
import com.exchange.core.settlement.OrderSettlementCalculator
import com.exchange.core.settlement.OrderSettlementCandidate
import com.exchange.core.settlement.SettlementExecution
import com.exchange.core.trading.funding.BoundedFundingExecution
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.history.admissionCommand
import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.execution.ExecuteAdmission
import com.exchange.core.trading.request.execution.ExecutionReceipt
import com.exchange.core.trading.request.execution.ExecutionReply
import com.exchange.core.trading.request.execution.TradingExecutionPhase
import com.exchange.core.trading.request.execution.TradingInvariantReason
import com.exchange.core.trading.request.execution.TradingInvariantViolation
import com.exchange.core.trading.request.execution.validateBoundedStage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.settlement.settlementExecution
import java.time.Instant

internal class BoundedExecution(
    private val phases: TradingExecution,
    private val settlementCalculator: OrderSettlementCalculator,
) {
    fun execute(
        command: ExecuteAdmission,
        at: Instant,
        observer: TradingExecutionObserver,
        owner: BoundedFundingState,
        input: BoundedFundingExecution,
        engine: MatchingEngine,
    ): ExecutionReply {
        val context = input.context
        val live = input.live
        var applying = false
        try {
            validateBoundedStage(TradingInvariantReason.PARTICIPANT_RELATION_INVALID, TradingExecutionPhase.SETTLEMENT_INPUT_VALIDATION) {
                check(live.phase == LiveOrderPhase.PENDING)
            }
            val order = live.order
            val matchingCommand = admissionCommand(order, context.market)
            val plan =
                phases.observedExecutionPhase(command.admissionSequence, TradingExecutionPhase.MATCHING_CANDIDATE, observer) {
                    validateBoundedStage(TradingInvariantReason.MATCHING_CANDIDATE_INVALID, TradingExecutionPhase.MATCHING_CANDIDATE) {
                        engine.prepareSubmit(matchingCommand)
                    }
                }
            val restingQuantity =
                (plan.events.lastOrNull() as? OrderEnteredBook)?.remainingQuantity ?: Quantity.ZERO
            val participants = ArrayList<OrderReservation>(plan.fills.size + 1)
            val participantBalances =
                phases.observedExecutionPhase(command.admissionSequence, TradingExecutionPhase.SETTLEMENT_INPUT_VALIDATION, observer) {
                    validateBoundedStage(
                        TradingInvariantReason.PARTICIPANT_RELATION_INVALID,
                        TradingExecutionPhase.SETTLEMENT_INPUT_VALIDATION,
                    ) {
                        validateParticipants(owner, input, plan, participants)
                        if (plan.fills.isEmpty()) {
                            owner.validateNoFillBalances(live, context)
                            emptyList()
                        } else {
                            owner.participantBalances(participants, context.market)
                        }
                    }
                }
            lateinit var executions: List<SettlementExecution>
            val settlement =
                phases.observedExecutionPhase(command.admissionSequence, TradingExecutionPhase.SETTLEMENT_CANDIDATE, observer) {
                    executions = boundedSettlementExecutions(input.manifest, context, plan, at)
                    validateBoundedStage(
                        TradingInvariantReason.SETTLEMENT_CALCULATION_INVALID,
                        TradingExecutionPhase.SETTLEMENT_CANDIDATE,
                    ) {
                        try {
                            if (executions.isEmpty()) {
                                settlementCalculator.calculateForParticipants(order, context.market, NoFills)
                            } else {
                                settlementCalculator.calculate(order, context.market, executions, participants, participantBalances)
                            }
                        } catch (_: InitialReservationValidationFailure) {
                            throw TradingInvariantViolation(
                                TradingInvariantReason.PARTICIPANT_RELATION_INVALID,
                                TradingExecutionPhase.SETTLEMENT_INPUT_VALIDATION,
                            )
                        }
                    }
                }
            val feeAsset = context.market.quoteAssetId
            val nextFeeRevenue =
                phases.observedExecutionPhase(command.admissionSequence, TradingExecutionPhase.RESULT_VALIDATION, observer) {
                    validateBoundedExecutionResult(owner, live, matchingCommand, plan, settlement, executions)
                    owner.prepareFeeRevenue(settlement, feeAsset)
                }
            val receipt =
                ExecutionReceipt(
                    live.admissionSequence,
                    live.marketAdmissionSequence,
                    order.marketId,
                    plan.lastEngineSequence,
                    executions.size,
                    !restingQuantity.isZero(),
                )
            applying = true
            phases.observedExecutionPhase(command.admissionSequence, TradingExecutionPhase.APPLY, observer) {
                phases.boundedMutation {
                    engine.apply(plan)
                    val terminal = owner.applyExecution(input, settlement, !restingQuantity.isZero(), nextFeeRevenue)
                    for (finished in terminal) {
                        engine.releaseTerminalOrderIdentity(finished.marketId, finished.orderId)
                    }
                }
            }
            return phases.observedExecutionPhase(command.admissionSequence, TradingExecutionPhase.COMPLETION, observer) {
                ExecutionReply.Applied(receipt)
            }
        } catch (failure: TradingInvariantViolation) {
            if (applying) {
                phases.block()
                owner.block()
            }
            throw failure
        } catch (failure: Throwable) {
            phases.block()
            owner.block()
            throw failure
        }
    }

    private fun validateParticipants(
        owner: BoundedFundingState,
        input: BoundedFundingExecution,
        plan: SubmitOrderPlan,
        participants: MutableList<OrderReservation>,
    ) {
        val context = input.context
        val live = input.live
        val order = live.order
        check(live.hasActiveReservation(context))
        if (plan.fills.isEmpty()) settlementCalculator.validateReservation(context.market, live.reservation)
        check(
            live.reservation.remainingQuantity == order.quantity &&
                live.reservation.remainingAmount == live.reservation.reservedAmount,
        )
        participants.add(live.reservation)
        for (fill in plan.fills) {
            val maker = checkNotNull(owner.liveOrder(order.marketId, fill.orderId)) { "book maker has no live order" }
            check(maker.phase == LiveOrderPhase.RESTING) { "book maker has not completed first execution" }
            check(maker.hasActiveReservation(context))
            check(
                maker.order.userId == fill.userId && maker.order.side == fill.side && maker.order.price == fill.price &&
                    maker.order.quantity == fill.originalQuantity &&
                    maker.reservation.remainingQuantity == fill.remainingQuantity,
            )
            participants.add(maker.reservation)
        }
    }

    private fun boundedSettlementExecutions(
        manifest: TradingClusterManifest,
        context: TradingMarketContext,
        plan: SubmitOrderPlan,
        at: Instant,
    ): List<SettlementExecution> {
        val executions = ArrayList<SettlementExecution>(plan.fills.size)
        for (event in plan.events) {
            if (event is TradeExecuted) {
                executions.add(
                    settlementExecution(
                        event,
                        at,
                        TradingIdentifiers.settlement(manifest.lineage, context.ordinal, event.engineSequence),
                    ),
                )
            }
        }
        return executions
    }

    private fun validateBoundedExecutionResult(
        owner: BoundedFundingState,
        live: TradingLiveOrderSnapshot,
        matchingCommand: SubmitOrderCommand,
        plan: SubmitOrderPlan,
        settlement: OrderSettlementCandidate,
        executions: List<SettlementExecution>,
    ) {
        validateBoundedStage(TradingInvariantReason.RESULT_RELATION_INVALID, TradingExecutionPhase.RESULT_VALIDATION) {
            validateBoundedJoint(live, plan, settlement, executions)
            plan.validateCompleteResult("EXECUTE:${live.marketAdmissionSequence}", matchingCommand)
            owner.validateSettlementCurrent(settlement)
        }
    }

    private fun validateBoundedJoint(
        live: TradingLiveOrderSnapshot,
        plan: SubmitOrderPlan,
        settlement: OrderSettlementCandidate,
        executions: List<SettlementExecution>,
    ) {
        check(settlement.order == live.order && settlement.settlements.size == executions.size)
        for (index in executions.indices) check(settlement.settlements[index].execution == executions[index])
        if (executions.isEmpty()) {
            check(settlement.balanceChanges.isEmpty() && settlement.reservationChanges.isEmpty())
            return
        }
        val next = settlement.reservationChanges.associate { it.next.orderId to it.next }
        for (fill in plan.fills) {
            check(
                requireNotNull(next.getValue(fill.orderId).remainingQuantity).value ==
                    fill.remainingQuantity.value - fill.filledQuantity.value,
            )
        }
        val restingQuantity = (plan.events.lastOrNull() as? OrderEnteredBook)?.remainingQuantity ?: Quantity.ZERO
        check(next.getValue(live.order.orderId).remainingQuantity == restingQuantity)
        for (fill in settlement.settlements) {
            check(fill.transaction.transactionType == LedgerTransactionType.SETTLEMENT)
            check(
                fill.transaction.ledgerTransactionId == fill.execution.ledgerTransactionId &&
                    fill.transaction.occurredAt == fill.execution.occurredAt,
            )
            check(fill.transaction.sourceEventId == "MATCHING:${fill.execution.marketId.value}:${fill.execution.engineSequence}")
        }
    }
}
