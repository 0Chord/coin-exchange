package com.exchange.core.api.trading.infrastructure.aeron.configuration

import com.exchange.core.trading.policy.PolicyAction
import com.exchange.core.trading.policy.PolicyAssignment
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.policy.TradingPolicyRelease
import com.exchange.core.trading.request.topology.ClusterLineage

/** 구성 변경과 일반 정책 발행을 구분한다. 같은 주문 스트림은 최초 버전과 소유자를 계속 사용한다. */
object PolicyExpansion {
    fun configurationHash(
        previous: SplitTradingConfiguration,
        release: TradingPolicyRelease,
        addedMarkets: List<PolicyAssignment>,
    ): String {
        val additions = MarketAddition.from(release, addedMarkets, previous.matchingLimitsByLineage.keys)
        return hash(ExpandedTradingConfiguration(previous, additions).build())
    }

    fun next(
        previous: SplitTradingConfiguration,
        change: TradingPolicyChange,
    ): SplitTradingConfiguration {
        val proposal = prepare(previous, change)
        proposal.plan.requireCommitCapacity(previous)
        return proposal.configuration
    }

    fun probe(
        previous: SplitTradingConfiguration,
        change: TradingPolicyChange,
    ) = frame(PolicyAction.PROBE_MARKETS, change, prepare(previous, change).plan.encode())

    fun lock(change: TradingPolicyChange) = frame(PolicyAction.LOCK_MARKETS, change)

    fun install(
        previous: SplitTradingConfiguration,
        change: TradingPolicyChange,
    ) = frame(PolicyAction.INSTALL_MARKETS, change, prepare(previous, change).plan.encode())

    fun commit(
        previous: SplitTradingConfiguration,
        change: TradingPolicyChange,
        proofs: Map<ClusterLineage, Long>,
    ): PolicyFrame {
        val plan = prepare(previous, change, proofs).plan
        plan.validateProofs(previous)
        return frame(PolicyAction.COMMIT_MARKETS, change, plan.encode())
    }

    fun open(
        previous: SplitTradingConfiguration,
        change: TradingPolicyChange,
    ): PolicyFrame {
        require(change.addedMarkets.isEmpty())
        require(previous.topology.fundsManifest.configurationVersion == change.expectedConfigurationVersion)
        require(hash(previous) == change.release?.configurationHash)
        return frame(PolicyAction.OPEN_MARKETS, change)
    }

    private fun hash(configuration: SplitTradingConfiguration) =
        PolicyTopology.configurationHash(configuration.topology.fundsManifest, configuration.topology.assignments)

    private fun prepare(
        previous: SplitTradingConfiguration,
        change: TradingPolicyChange,
        proofs: Map<ClusterLineage, Long> = emptyMap(),
    ): PreparedMarketExpansion {
        val release = requireNotNull(change.release)
        require(change.lineage == PolicyTopology.lineage(previous.fundsLineage))
        require(change.expectedConfigurationVersion == previous.topology.fundsManifest.configurationVersion)
        require(change.expectedPolicyVersion == release.parentVersion && release.version > release.parentVersion)
        val additions = MarketAddition.from(release, change.addedMarkets, previous.matchingLimitsByLineage.keys)
        val next = ExpandedTradingConfiguration(previous, additions).build()
        require(next.topology.fundsManifest.configurationVersion == release.configurationVersion)
        require(hash(next) == release.configurationHash)
        val plan = MarketExpansionPlan(previous.resultTopologySha256, next.resultTopologySha256, release.version, additions, proofs)
        return PreparedMarketExpansion(next, plan)
    }

    private fun frame(
        action: PolicyAction,
        change: TradingPolicyChange,
        payload: ByteArray = byteArrayOf(),
    ): PolicyFrame {
        val bytes = PolicyCodec.encodeChange(change)
        return PolicyFrame(
            action,
            change.lineage,
            change.changeSeq,
            change.changeId,
            change.previousHash,
            PolicyCodec.hash(bytes),
            bytes.size,
            payload = payload,
        )
    }
}
