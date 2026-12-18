package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.PolicySignature
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.trading.protocol.MatchingIntakeReply
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.dispatch.FundsDispatchAckStatus
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.CancelReply
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.cluster.service.ClientSession

internal class SplitOrderHandler(
    private val node: SplitTradingSession,
    private val replies: SplitClusterReplies,
    private val delivery: SplitDeliveryReads,
) {
    private val policies = SplitPolicyHandler(node, delivery)
    private val funding = SplitFundingControl(node)
    private val batch = SplitAdmissionBatch(node, replies, funding)

    fun handle(
        session: ClientSession?,
        timestamp: Long,
        bytes: ByteArray,
    ) {
        val envelope =
            try {
                replies.codec.decode(bytes)
            } catch (_: IllegalArgumentException) {
                node.malformedMessages++
                return
            }
        val command = envelope.command
        val correlation = envelope.correlationId
        val reply =
            when (command) {
                SplitOrderDeliveryCommand.DescribePeer -> {
                    describe(correlation)
                }

                is SplitOrderDeliveryCommand.InitializeRole -> {
                    initialize(correlation, command)
                }

                is SplitOrderDeliveryCommand.ApplyPolicy -> {
                    applyPolicy(correlation, command)
                }

                is SplitOrderDeliveryCommand.ActivateMarkets -> {
                    val status = activateMarkets(command)
                    replies.response(correlation, status)
                }

                is SplitOrderDeliveryCommand.Control -> {
                    control(correlation, command.command, timestamp)
                }

                is SplitOrderDeliveryCommand.ControlBatch -> {
                    return batch.admit(command, timestamp, session)
                }

                is SplitOrderDeliveryCommand.Cancel -> {
                    cancel(correlation, command)
                }

                is SplitOrderDeliveryCommand.Apply -> {
                    applyOrder(correlation, command.input, timestamp)
                }

                is SplitOrderDeliveryCommand.ApplyBatch -> {
                    val applied = applyOrderBatch(correlation, command.inputs, timestamp)
                    delivery.publishMatchingResults()
                    applied
                }

                is SplitOrderDeliveryCommand.RecordAck -> {
                    acknowledge(correlation, command)
                }
            }
        node.refreshReadiness()
        replies.send(session, reply)
    }

    private fun applyPolicy(
        correlation: Long,
        command: SplitOrderDeliveryCommand.ApplyPolicy,
    ): SplitOrderDeliveryReply {
        val key = node.configuration.policyPublicKey
        if (key == null || !PolicySignature.verify(command.frame, command.signature, key)) {
            return replies.response(correlation, "POLICY_FORBIDDEN")
        }
        if (!node.tradingReady) return replies.response(correlation, "NOT_READY")
        val result = policies.apply(command)
        return replies.response(correlation, "POLICY").copy(policy = result)
    }

    private fun describe(correlation: Long): SplitOrderDeliveryReply {
        val prepared =
            node.targetConfiguration.topologySha256.takeIf {
                node.tradingReady && node.targetConfiguration.previousConfiguration === node.configuration
            }
        return replies.response(correlation, "DESCRIBED").copy(preparedActivationSha256 = prepared)
    }

    private fun initialize(
        correlation: Long,
        command: SplitOrderDeliveryCommand.InitializeRole,
    ): SplitOrderDeliveryReply {
        if (command.topologySha256 != node.configuration.topologySha256) return replies.response(correlation, "TOPOLOGY_CONFLICT")
        val initialized =
            when (node.role) {
                TradingServiceRole.FUNDS -> checkNotNull(node.funds).initialize(node.configuration.topology.fundsManifest)
                TradingServiceRole.MATCHING -> checkNotNull(node.matching).initialize()
                TradingServiceRole.INTEGRATED -> error("split role required")
            }
        node.refreshReadiness()
        delivery.refreshGeneration()
        return replies.response(correlation, initialized.name)
    }

    private fun control(
        correlation: Long,
        command: BoundedTradingCommand,
        timestamp: Long,
    ): SplitOrderDeliveryReply {
        if (node.role != TradingServiceRole.FUNDS) return replies.response(correlation, "WRONG_ROLE")
        val result = funding.execute(correlation, command, timestamp)
        return replies.response(correlation, result.code).copy(control = result)
    }

    private fun cancel(
        correlation: Long,
        command: SplitOrderDeliveryCommand.Cancel,
    ): SplitOrderDeliveryReply {
        if (node.role != TradingServiceRole.FUNDS) return replies.response(correlation, "WRONG_ROLE")
        if (!node.tradingReady) return replies.response(correlation, "NOT_READY")
        if (!node.resultDeliveryEnabled) return replies.response(correlation, "UNSUPPORTED_COMMAND")
        return when (val recorded = checkNotNull(node.funds).admitCancel(command.token, command.intent)) {
            is CancelReply.Refused -> replies.response(correlation, recorded.reason)
            is CancelReply.Recorded -> replies.response(correlation, recorded.receipt.code.name).copy(cancellation = recorded.receipt)
        }
    }

    private fun acknowledge(
        correlation: Long,
        command: SplitOrderDeliveryCommand.RecordAck,
    ): SplitOrderDeliveryReply {
        if (node.role != TradingServiceRole.FUNDS) return replies.response(correlation, "WRONG_ROLE")
        if (!node.tradingReady) return replies.response(correlation, "NOT_READY")
        val recorded = checkNotNull(node.funds).acknowledgeMatchingApplied(command.ack)
        val ack =
            if (recorded.status == FundsDispatchAckStatus.ACKNOWLEDGED) {
                FundsMatchingAppliedAck(command.ack.stream, recorded.matchingAppliedThrough, command.ack.context)
            } else {
                null
            }
        return replies.response(correlation, recorded.status.name).copy(ack = ack)
    }

    private fun applyOrder(
        correlation: Long,
        input: FundsOrderDispatch,
        timestamp: Long,
    ): SplitOrderDeliveryReply {
        if (node.role != TradingServiceRole.MATCHING) return replies.response(correlation, "WRONG_ROLE")
        if (!node.tradingReady) return replies.response(correlation, "NOT_READY")
        val applied = applyMatchingInput(input, timestamp)
        delivery.publishMatchingResults()
        return replies.response(correlation, applied.status.name).copy(ack = applied.ack, expectedSequence = applied.expectedSequence)
    }

    private fun applyMatchingInput(
        input: FundsOrderDispatch,
        timestamp: Long,
    ): MatchingIntakeReply {
        val applied = checkNotNull(node.matching).apply(input, timestamp)
        val archive = node.onMatchingArchiveResult
        if (archive != null) {
            applied.expirations.forEach(archive)
            if (applied.status == MatchingIntakeStatus.APPLIED) archive(checkNotNull(applied.result))
        }
        return applied
    }

    private fun applyOrderBatch(
        correlation: Long,
        inputs: List<FundsOrderDispatch>,
        timestamp: Long,
    ): SplitOrderDeliveryReply {
        if (node.role != TradingServiceRole.MATCHING) return replies.response(correlation, "WRONG_ROLE")
        if (!node.tradingReady) return replies.response(correlation, "NOT_READY")

        var ack: FundsMatchingAppliedAck? = null
        var status = MatchingIntakeStatus.APPLIED
        for (input in inputs) {
            val applied = applyMatchingInput(input, timestamp)
            status = applied.status
            when (status) {
                MatchingIntakeStatus.APPLIED, MatchingIntakeStatus.DUPLICATE, MatchingIntakeStatus.PRUNED -> {
                    ack = checkNotNull(applied.ack)
                }

                MatchingIntakeStatus.BUSY -> {
                    return replies.response(correlation, status.name).copy(ack = ack, expectedSequence = input.dispatchSequence)
                }

                else -> {
                    return replies.response(correlation, status.name).copy(expectedSequence = applied.expectedSequence)
                }
            }
        }
        return replies.response(correlation, status.name).copy(ack = ack)
    }

    private fun activateMarkets(command: SplitOrderDeliveryCommand.ActivateMarkets): String {
        if (node.configuration.policyPublicKey != null) return "TOPOLOGY_CONFLICT"
        val next = node.configurationHistory.singleOrNull { it.topologySha256 == command.nextTopologySha256 }
        checkNotNull(next) { "확정 마켓 활성화에 필요한 구성 이력이 없습니다" }
        val previous = checkNotNull(next.previousConfiguration) { "선행 마켓 구성이 없습니다" }
        check(previous.topologySha256 == command.previousTopologySha256) { "마켓 활성화의 선행 증명이 다릅니다" }
        if (next.topology.fundsManifest.configurationVersion <= node.configuration.topology.fundsManifest.configurationVersion) {
            return "ALREADY_ACTIVATED"
        }
        check(node.configuration === previous && node.tradingReady) { "마켓 활성화가 현재 실행 구성과 이어지지 않습니다" }
        val nextFunds = node.newFunds(next)
        val nextMatching = node.newMatching(next)
        if (nextFunds != null) {
            val saved = MarketActivationState(next).expandFunds(checkNotNull(node.funds).fundsRecoveryState())
            val calculator = next.settlementCalculator(reuseSettlementPostings = node.fundsArchiveFacts?.reusesSettlementPostings == true)
            nextFunds.restoreFundsRecoveryState(saved, calculator)
        }
        if (nextMatching !=
            null
        ) {
            nextMatching.restore(MarketActivationState(next).expandMatching(checkNotNull(node.matching).recoveryState()))
        }
        delivery.invalidateGeneration("새 마켓 활성화로 전달 조회 세대가 변경됐습니다")
        node.useConfiguration(next, nextFunds, nextMatching)
        node.refreshReadiness()
        delivery.refreshGeneration()
        return "ACTIVATED"
    }
}
