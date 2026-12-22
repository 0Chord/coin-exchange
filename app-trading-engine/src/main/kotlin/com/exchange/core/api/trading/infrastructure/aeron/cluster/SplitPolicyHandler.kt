package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.aeron.configuration.MarketExpansionPlan
import com.exchange.core.api.trading.infrastructure.aeron.configuration.PolicyExpansion
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.trading.policy.PolicyAction
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyReply
import com.exchange.core.trading.policy.PolicySnapshot
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.request.topology.TradingServiceRole

internal class SplitPolicyHandler(
    private val node: SplitTradingSession,
    private val delivery: SplitDeliveryReads,
) {
    fun apply(command: SplitOrderDeliveryCommand.ApplyPolicy): PolicyReply {
        val frame = command.frame
        if (frame.lineage != PolicyTopology.lineage(node.configuration.fundsLineage)) return PolicyReply("CONFLICT")
        return when (frame.action) {
            PolicyAction.PROBE_MARKETS, PolicyAction.INSTALL_MARKETS -> prepareMatching(command)
            PolicyAction.LOCK_MARKETS -> lockFunds(frame)
            PolicyAction.COMMIT_MARKETS -> activateFunds(command)
            else -> node.funds?.policy(frame, node.appliedLogPosition) ?: PolicyReply("UNSUPPORTED")
        }
    }

    private fun prepareMatching(command: SplitOrderDeliveryCommand.ApplyPolicy): PolicyReply {
        if (node.role != TradingServiceRole.MATCHING) return PolicyReply("UNSUPPORTED")
        val frame = command.frame
        node.expansions.decided(frame)?.let { return PolicyReply("DECIDED", it) }
        val plan: MarketExpansionPlan
        val next: SplitTradingConfiguration
        try {
            plan = MarketExpansionPlan.decode(frame.payload)
            require(plan.proofs.isEmpty() && frame.index == 0)
            next = plan.build(node.configuration)
        } catch (_: IllegalArgumentException) {
            return PolicyReply("INVALID")
        }
        if (frame.action == PolicyAction.PROBE_MARKETS) return PolicyReply("READY")
        val nextMatching = checkNotNull(node.newMatching(next))
        nextMatching.restore(MarketActivationState(next).expandMatching(checkNotNull(node.matching).recoveryState()))
        val decision = node.expansions.record(command, node.appliedLogPosition, next, plan.policyVersion)
        delivery.invalidateGeneration("매칭 스트림 구성이 변경됐습니다")
        node.useConfiguration(next, null, nextMatching)
        refresh()
        return PolicyReply("DECIDED", decision)
    }

    private fun lockFunds(frame: PolicyFrame): PolicyReply {
        val funds = node.funds ?: return PolicyReply("UNSUPPORTED")
        val change = funds.sealedPolicyChange(frame) ?: return funds.policy(frame, node.appliedLogPosition)
        val next =
            try {
                PolicyExpansion.next(node.configuration, change)
            } catch (_: IllegalArgumentException) {
                return PolicyReply("INVALID")
            }
        val result = funds.policy(frame, node.appliedLogPosition, next.topology)
        if (result.status == "READY") node.preparedConfiguration = next
        return result
    }

    private fun activateFunds(command: SplitOrderDeliveryCommand.ApplyPolicy): PolicyReply {
        val funds = node.funds ?: return PolicyReply("UNSUPPORTED")
        val frame = command.frame
        node.expansions.decided(frame)?.let { return PolicyReply("DECIDED", it) }
        val next = node.preparedConfiguration ?: return PolicyReply("LOCK_REQUIRED")
        val change = funds.sealedPolicyChange(frame) ?: return PolicyReply("CONFLICT")
        val snapshot: PolicySnapshot
        try {
            val plan = MarketExpansionPlan.decode(frame.payload)
            plan.validateProofs(node.configuration)
            val expected = PolicyExpansion.commit(node.configuration, change, plan.proofs)
            require(frame.index == 0 && frame.payload.contentEquals(expected.payload))
            snapshot = funds.expandedPolicy(frame, node.appliedLogPosition, next.topology)
        } catch (_: IllegalArgumentException) {
            return PolicyReply("INVALID")
        }
        val saved = MarketActivationState(next).expandFunds(funds.fundsRecoveryState(), snapshot)
        val nextFunds = checkNotNull(node.newFunds(next))
        val calculator = next.settlementCalculator(reuseSettlementPostings = node.fundsArchiveFacts?.reusesSettlementPostings == true)
        nextFunds.restoreFundsRecoveryState(saved, calculator)
        val decision = checkNotNull(snapshot.decision)
        check(node.expansions.record(command, node.appliedLogPosition, next, decision.policyVersion) == decision)
        delivery.invalidateGeneration("자금 스트림 구성이 변경됐습니다")
        node.useConfiguration(next, nextFunds, null)
        node.preparedConfiguration = null
        refresh()
        return PolicyReply("DECIDED", decision)
    }

    private fun refresh() {
        node.refreshReadiness()
        delivery.refreshGeneration()
    }
}
