package com.exchange.core.api.trading.infrastructure.aeron.market

import com.exchange.core.api.market.application.model.MarketConfigurationActivationStatus
import com.exchange.core.api.market.application.model.MarketConfigurationError
import com.exchange.core.api.market.application.model.MarketConfigurationException
import com.exchange.core.api.market.application.model.MarketConfigurationRelease
import com.exchange.core.api.market.application.model.MarketConfigurationStage
import com.exchange.core.api.market.application.port.MarketConfigurationActivation
import com.exchange.core.api.market.infrastructure.configuration.MarketConfigurationDocument
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.TradingServiceRole

/** 기존 복구 설정으로 기동한 매칭 담당을 먼저 확정하고, 공통 자금의 확정은 마지막에 요청한다. */
internal class AeronMarketConfigurationActivation(
    private val nodes: () -> List<SplitTradingNodeSettings>,
    private val verifiedVersion: () -> Long?,
    private val verificationFailed: () -> Boolean,
    private val verifyAssetScales: (SplitTradingConfiguration) -> Unit,
) : MarketConfigurationActivation {
    /** 모든 역할이 준비되기 전에 활성화 명령을 확정하면 복구 시에도 잘못된 배치가 재생된다. */
    override fun activate(release: MarketConfigurationRelease): MarketConfigurationActivationStatus {
        val targets = selectedNodes(release) ?: unavailable(release, "activation-setup")
        val current = projectedStatus(release)
        if (current.stage != MarketConfigurationStage.PREPARING) return current
        val configured = targets.last().configuration
        if (configured.previousConfiguration != null) verifyAssetScales(configured)
        val command =
            configured.previousConfiguration?.let {
                SplitOrderDeliveryCommand.ActivateMarkets(it.topologySha256, configured.topologySha256)
            }
        val peers = targets.map { target -> describe(target) ?: unavailable(release, "activation-peer") }
        if (peers.all { active(it, configured) }) return projectedStatus(release)
        if (command == null || peers.any { !active(it, configured) && it.preparedActivationSha256 != configured.topologySha256 }) {
            unavailable(release, "activation-preparation")
        }

        for ((target, peer) in targets.zip(peers)) {
            if (active(peer, configured)) continue
            val response = request(target, command) ?: unavailable(release, "activation-confirmation")
            if (response.code !in setOf("ACTIVATED", "ALREADY_ACTIVATED") || !active(response, configured)) {
                unavailable(release, "activation-confirmation")
            }
        }
        return projectedStatus(release)
    }

    override fun status(release: MarketConfigurationRelease): MarketConfigurationActivationStatus {
        if (selectedNodes(release) == null) return status(release, MarketConfigurationStage.REGISTERED)
        return projectedStatus(release)
    }

    private fun projectedStatus(release: MarketConfigurationRelease): MarketConfigurationActivationStatus =
        when {
            verificationFailed() -> status(release, MarketConfigurationStage.FAILED, "QUERY_INCONSISTENT")
            verifiedVersion() == release.configVersion -> status(release, MarketConfigurationStage.ACTIVE)
            else -> status(release, MarketConfigurationStage.PREPARING)
        }

    private fun selectedNodes(release: MarketConfigurationRelease): List<SplitTradingNodeSettings>? {
        val selected = nodes()
        val funds = selected.firstOrNull { it.role == TradingServiceRole.FUNDS } ?: return null
        val manifest = funds.configuration.topology.fundsManifest
        if (manifest.configurationVersion != release.configVersion) return null
        val registered = MarketConfigurationDocument.parse(release.document)
        val definitions = registered.all().associate { it.market.marketId to (it.market to it.feePolicySnapshot) }
        val expected = manifest.markets.associate { it.market.marketId to (it.market to it.feePolicySnapshot) }
        if (definitions != expected || registered.assetScales != manifest.assetScales) {
            throw MarketConfigurationException(MarketConfigurationError.CONTENT_CONFLICT, "activation-manifest", release.configVersion)
        }
        val matching =
            selected
                .filter { it.role == TradingServiceRole.MATCHING }
                .distinctBy { it.configuration.matchingLineage }
        return matching + funds
    }

    private fun describe(target: SplitTradingNodeSettings): SplitOrderDeliveryReply? =
        request(target, SplitOrderDeliveryCommand.DescribePeer)?.takeIf { it.code == "DESCRIBED" }

    private fun request(
        target: SplitTradingNodeSettings,
        command: SplitOrderDeliveryCommand,
    ): SplitOrderDeliveryReply? {
        val matching = target.role == TradingServiceRole.MATCHING
        val lineage = if (matching) target.configuration.matchingLineage else target.configuration.fundsLineage
        val endpoint = target.endpoint(matching).copy(egressEndpoint = "${target.transport.advertisedHost}:0")
        return try {
            SplitOrderDeliveryClient(endpoint).use { it.request(command) }.takeIf { it.lineage == lineage && it.role == target.role }
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun active(
        peer: SplitOrderDeliveryReply,
        target: SplitTradingConfiguration,
    ): Boolean = peer.topologySha256 == target.topologySha256 && peer.lifecycle == TradingLifecycle.RUNNING.name

    private fun status(
        release: MarketConfigurationRelease,
        stage: MarketConfigurationStage,
        reason: String? = null,
    ) = MarketConfigurationActivationStatus(release.configVersion, stage, reason)

    private fun unavailable(
        release: MarketConfigurationRelease,
        stage: String,
    ): Nothing = throw MarketConfigurationException(MarketConfigurationError.RESULT_UNCONFIRMED, stage, release.configVersion)
}
