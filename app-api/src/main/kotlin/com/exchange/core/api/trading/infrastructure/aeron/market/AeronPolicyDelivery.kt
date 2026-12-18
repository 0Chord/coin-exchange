package com.exchange.core.api.trading.infrastructure.aeron.market

import com.exchange.core.api.market.application.port.PolicyDelivery
import com.exchange.core.api.trading.infrastructure.aeron.configuration.PolicyExpansion
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.transport.AeronSplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.order.PolicySignature
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.trading.policy.PolicyAction
import com.exchange.core.trading.policy.PolicyDecision
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyMarketStatus
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyReply
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.policy.TradingPolicyRelease
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole

internal class AeronPolicyDelivery(
    private val endpoints: List<SplitOrderDeliveryEndpoint>,
    private val lineage: ClusterLineage,
    private val topology: String,
    private val privateKey: String,
    publicKey: String,
    private val factory: SplitOrderDeliveryConnectionFactory = AeronSplitOrderDeliveryConnectionFactory,
    private val configurations: AppliedTradingConfigurations? = null,
    private val active: (() -> TradingPolicyRelease)? = null,
    private val matching: Map<ClusterLineage, List<SplitOrderDeliveryEndpoint>> = emptyMap(),
    private val ready: (TradingPolicyRelease) -> Boolean = { false },
) : PolicyDelivery {
    init {
        require(endpoints.isNotEmpty() && endpoints.all { it.inputContractVersion == 2 })
        val probe = PolicyFrame(PolicyAction.STATUS, PolicyTopology.lineage(lineage), 0, "key-check", "", topology, 0)
        val matches =
            try {
                PolicySignature.verify(probe, PolicySignature.sign(probe, privateKey), publicKey)
            } catch (_: Exception) {
                false
            }
        require(matches) { "거래 정책 서명 키와 엔진 공개 키를 확인하세요" }
    }

    override fun deliver(
        change: TradingPolicyChange,
        abort: Boolean,
    ): PolicyDecision? {
        require(change.lineage == PolicyTopology.lineage(lineage))
        val previous = configurations?.refresh()
        val next = if (change.addedMarkets.isEmpty()) null else requireNotNull(configurations).expand(requireNotNull(previous), change)
        return connect(endpoints) { funds ->
            val result = transfer(funds, change, abort, previous, next)
            if (result?.status == "LOCKED" && abort && next != null) {
                transfer(funds, change, false, previous, next)?.decision
            } else {
                result?.decision
            }
        }
    }

    private fun <T> connect(
        peers: List<SplitOrderDeliveryEndpoint>,
        execute: (SplitOrderDeliveryClient) -> T?,
    ): T? {
        for (endpoint in peers) {
            if (Thread.currentThread().isInterrupted) return null
            try {
                SplitOrderDeliveryClient(endpoint, factory = factory).use { client ->
                    return execute(client)
                }
            } catch (_: RuntimeException) {
                continue
            }
        }
        return null
    }

    private fun transfer(
        funds: SplitOrderDeliveryClient,
        change: TradingPolicyChange,
        abort: Boolean,
        previous: SplitTradingConfiguration?,
        next: SplitTradingConfiguration?,
    ): PolicyReply? {
        val current = previous?.topologySha256 ?: topology
        val target = next?.topologySha256 ?: current

        fun send(frame: PolicyFrame) = signed(funds, frame, change, TradingServiceRole.FUNDS, lineage, current, target)
        for (frame in PolicyTransfer.transfer(change, abort)) {
            if (frame.action == PolicyAction.COMMIT && previous != null) {
                if (next != null) {
                    val probe = PolicyExpansion.probe(previous, change)
                    val install = PolicyExpansion.install(previous, change)
                    val proofs = mutableMapOf<ClusterLineage, Long>()
                    if (matching.isEmpty() || matching.keys != previous.matchingDeclarations.map { it.lineage }.toSet()) return null
                    for ((peer, candidates) in matching) {
                        val checked =
                            connect(candidates) {
                                signed(it, probe, change, TradingServiceRole.MATCHING, peer, current, target)
                            } ?: return null
                        if (checked.status != "READY") {
                            proofs[peer] = checked.appliedPosition() ?: return null
                        }
                    }
                    val lock = send(PolicyExpansion.lock(change)) ?: return null
                    if (lock.status != "READY") return lock
                    for ((peer, candidates) in matching) {
                        if (peer !in proofs) {
                            val result =
                                connect(candidates) {
                                    signed(it, install, change, TradingServiceRole.MATCHING, peer, current, target)
                                }
                            proofs[peer] = result?.appliedPosition() ?: return null
                        }
                    }
                    return send(PolicyExpansion.commit(previous, change, proofs))
                }
                val release = change.release
                if (release != null) {
                    val published = requireNotNull(active).invoke()
                    val opening =
                        published.markets
                            .filter { it.status == PolicyMarketStatus.PREPARING }
                            .map { it.marketId }
                            .toSet()
                    if (release.markets.any { it.marketId in opening && it.status == PolicyMarketStatus.OPEN }) {
                        if (published.version != change.expectedPolicyVersion || !ready(published)) return null
                        if (!describe(funds, TradingServiceRole.FUNDS, lineage, current)) return null
                        if (matching.keys != previous.matchingDeclarations.map { it.lineage }.toSet()) return null
                        for ((peer, candidates) in matching) {
                            if (connect(candidates) { describe(it, TradingServiceRole.MATCHING, peer, current) } != true) return null
                        }
                        return send(PolicyExpansion.open(previous, change))
                    }
                }
            }
            val result = send(frame) ?: return null
            if (result.status != "READY") return result
        }
        return null
    }

    private fun PolicyReply.appliedPosition() = decision?.takeIf { it.outcome == PolicyOutcome.APPLIED }?.logPosition

    private fun describe(
        client: SplitOrderDeliveryClient,
        role: TradingServiceRole,
        peer: ClusterLineage,
        current: String,
    ): Boolean {
        val reply = client.request(SplitOrderDeliveryCommand.DescribePeer)
        return reply.code == "DESCRIBED" && reply.matches(role, peer, current) && reply.appliedLogPosition > 0
    }

    private fun SplitOrderDeliveryReply.matches(
        expectedRole: TradingServiceRole,
        peer: ClusterLineage,
        hash: String,
    ) = role == expectedRole && lineage == peer && topologySha256 == hash && lifecycle == TradingLifecycle.RUNNING.name

    private fun signed(
        client: SplitOrderDeliveryClient,
        frame: PolicyFrame,
        change: TradingPolicyChange,
        role: TradingServiceRole,
        peer: ClusterLineage,
        current: String,
        target: String,
    ): PolicyReply? {
        val command = SplitOrderDeliveryCommand.ApplyPolicy(frame, PolicySignature.sign(frame, privateKey))
        val reply = client.request(command)
        if (reply.code != "POLICY") return null
        val result = reply.policy ?: return null
        val decision = result.decision
        val applied = decision?.outcome == PolicyOutcome.APPLIED
        if (!reply.matches(role, peer, if (applied) target else current)) return null
        if (decision == null) return result.takeIf { it.status == "READY" || it.status == "LOCKED" }
        val release = change.release.takeIf { applied }
        return result.takeIf {
            result.status == "DECIDED" && decision.changeId == change.changeId && decision.changeSeq == change.changeSeq &&
                decision.commandHash == frame.commandHash && decision.logPosition in 1..reply.appliedLogPosition &&
                decision.configurationVersion == (release?.configurationVersion ?: change.expectedConfigurationVersion) &&
                decision.policyVersion == (release?.version ?: change.expectedPolicyVersion)
        }
    }
}
