package com.exchange.core.api.trading.infrastructure.aeron.cli

import com.exchange.core.api.trading.infrastructure.aeron.bootstrap.DevelopmentFundingNode
import com.exchange.core.api.trading.infrastructure.aeron.service.FundingObservation
import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings

internal object FundingNodeFields {
    fun ready(
        config: DevelopmentFundingSettings,
        node: DevelopmentFundingNode,
    ): Map<String, Any?> =
        mapOf(
            "kind" to "READY",
            "runId" to config.runId,
            "memberId" to config.memberId,
            "pid" to ProcessHandle.current().pid(),
            "role" to node.role.name,
            "tradingReady" to node.tradingReady,
            "protocol" to if (config.boundedManifest == null) "legacy-wire2" else "bounded-wire3",
            "settings" to
                mapOf(
                    "clusterId" to config.clusterId,
                    "serviceId" to config.serviceId,
                    "members" to config.members,
                    "runRoot" to config.runRoot.toString(),
                    "driverDirectory" to config.driverDirectory,
                    "archiveDirectory" to config.archiveDirectory.toString(),
                    "clusterDirectory" to config.clusterDirectory.toString(),
                    "recoverExisting" to config.recoverExisting,
                    "storageLevels" to node.storageLevels,
                    "markets" to TradingValueFields.markets(config.markets),
                    "marketConfigVersion" to config.markets.configurationVersion,
                    "marketConfigSha256" to config.markets.contentSha256,
                ),
        )

    /** 불변 관찰의 의미 필드만 펼친다. 역할과 응답 시도는 업무 상태 밖에 둔다. */
    fun applied(
        config: DevelopmentFundingSettings,
        observation: FundingObservation,
    ): Map<String, Any?> {
        val funding = observation.result?.let(FundingResultFields::funding)
        val admission = observation.admissionResult?.let(FundingResultFields::admission)
        return mapOf(
            "kind" to if (observation.failure == null) "APPLIED" else "ERROR",
            "runId" to config.runId,
            "memberId" to config.memberId,
            "role" to observation.appliedRole,
            "position" to observation.position,
            "inputKind" to
                when {
                    observation.executionSequence != null -> "EXECUTION"
                    funding != null -> "FUNDING"
                    admission != null -> "ORDER"
                    else -> null
                },
            "executionSequence" to observation.executionSequence,
            "preparationId" to funding?.get("preparationId"),
            "userId" to (funding?.get("userId") ?: admission?.get("userId")),
            "requestId" to admission?.get("requestId"),
            "marketId" to admission?.get("marketId"),
            "orderId" to admission?.get("orderId"),
            "failure" to observation.failure,
            "replyStatus" to observation.replyStatus,
            "result" to (funding ?: admission),
            "state" to observation.snapshot?.let(TradingSnapshotFields::snapshot),
        )
    }
}
