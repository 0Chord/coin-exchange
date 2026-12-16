package com.exchange.core.api.trading.infrastructure.aeron.settings

import com.exchange.core.api.market.application.model.ConfiguredMarket
import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.trading.infrastructure.aeron.configuration.FundsOrderDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.MatchingResultDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.configuration.splitQueryRetentionConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.trading.protocol.MarketMatchingIntakeLimits
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.nio.file.Files
import java.nio.file.Path

/** 마켓 manifest의 버전 순서대로 이전 구성과 현재 구성을 연결한다. */
internal class SplitClusterSettings(
    private val environment: Map<String, String> = System.getenv(),
) {
    private val matchingOwners = SplitMatchingOwners(environment)

    fun node(): SplitTradingNodeSettings {
        require(environment["SPLIT_MODE"] in setOf("ORDER_DELIVERY_DEV", "RESULT_SETTLEMENT_DEV")) { "분리 노드는 명시한 개발 모드가 필요합니다" }

        val role = TradingServiceRole.parse(required("SPLIT_ROLE"))
        require(role == TradingServiceRole.FUNDS || role == TradingServiceRole.MATCHING)
        val configuration = readConfiguration()
        val manifest = configuration.topology.fundsManifest
        val matchingTargets = matchingOwners.read(manifest).mapNotNull { it.target }
        val transport =
            DevelopmentFundingSettings(
                runRoot = Path.of(required("FUNDING_RUN_ROOT")),
                basePort = required("FUNDING_BASE_PORT").toInt(),
                startupTimeoutMs = 60_000,
                memberId = required("FUNDING_MEMBER_ID").toInt(),
                advertisedHost = required("FUNDING_HOST"),
                bindHost = environment["FUNDING_BIND_HOST"] ?: "0.0.0.0",
                clusterMembers = required("FUNDING_MEMBERS"),
                runId = required("FUNDING_RUN_ID"),
                recoverExisting = environment["FUNDING_RECOVER_EXISTING"]?.toBooleanStrict() ?: false,
                boundedManifest = manifest,
                markets = MarketRegistry(manifest.markets.map { ConfiguredMarket(it.market, it.feePolicySnapshot) }),
                driverRoot = environment["FUNDING_DRIVER_ROOT"]?.let(Path::of),
            )
        return SplitTradingNodeSettings(
            transport,
            role,
            configuration,
            required("SPLIT_FUNDS_INGRESS"),
            if (matchingTargets.isEmpty()) {
                required("SPLIT_MATCHING_INGRESS")
            } else {
                matchingTargets.single { it.lineage == configuration.matchingLineage }.ingressEndpoints
            },
            required("SPLIT_MODE"),
            matchingTargets,
            fundsFragmentLimit = environment["SPLIT_FUNDS_FRAGMENT_LIMIT"]?.toInt() ?: TradingAeronRuntime.INGRESS_FRAGMENT_LIMIT,
        )
    }

    fun readConfiguration(): SplitTradingConfiguration {
        val manifestPath = Path.of(requireNotNull(environment["SPLIT_MANIFEST"]) { "SPLIT_MANIFEST 설정이 필요합니다" })
        val priorPaths = environment["SPLIT_PREVIOUS_MANIFESTS"]?.split(',')?.map { Path.of(it.trim()) }.orEmpty()
        require(priorPaths.size <= 31 && priorPaths.distinct().size == priorPaths.size && manifestPath !in priorPaths)
        val codec = BoundedTradingStateCodec()

        fun readManifest(path: Path): TradingClusterManifest {
            require(path.isAbsolute && Files.size(path) in 1..BoundedTradingStateCodec.MAX_MANIFEST_BYTES)
            return codec.decodeManifest(Files.readAllBytes(path))
        }

        var prior: SplitTradingConfiguration? = null
        for (path in priorPaths) {
            prior = configuration(readManifest(path), previous = prior, historical = true)
        }
        return configuration(readManifest(manifestPath), previous = prior)
    }

    fun configuration(
        manifest: TradingClusterManifest,
        previous: SplitTradingConfiguration? = null,
        historical: Boolean = false,
    ): SplitTradingConfiguration {
        val owners = matchingOwners.read(manifest, historical)
        val topology =
            TradingRoleTopology(
                manifest,
                owners.flatMap { owner ->
                    owner.markets.map { TradingMarketAssignment(it.market.marketId, owner.lineage, owner.ownershipEpoch) }
                },
            )

        val matchingDeclarations = owners.map { declaration(topology, TradingServiceRole.MATCHING, it.lineage, it.markets) }
        val selectedLineage = matchingOwners.selectedLineage(owners)
        val matchingDeclaration = matchingDeclarations.singleOrNull { it.lineage == selectedLineage }
        requireNotNull(matchingDeclaration) { "자기 매칭 담당이 전체 선언에 없습니다" }
        val resultEntries = environment["SPLIT_MAX_RESULT_ENTRIES"]?.toInt() ?: 4_096
        val activeOrders = environment["SPLIT_MAX_MATCHING_ACTIVE"]?.toInt() ?: 8_192
        val deliveryLimits =
            FundsOrderDeliveryLimits(
                maxReadEntries = environment["SPLIT_ORDER_MAX_READ_ENTRIES"]?.toInt() ?: 64,
                maxInFlightEntries = environment["SPLIT_ORDER_MAX_IN_FLIGHT_ENTRIES"]?.toInt() ?: 64,
            )
        val resultDeliveryLimits =
            MatchingResultDeliveryLimits(
                maxReadEntries = environment["SPLIT_RESULT_MAX_READ_ENTRIES"]?.toInt() ?: 8,
                maxInFlightEntries = environment["SPLIT_RESULT_MAX_IN_FLIGHT_ENTRIES"]?.toInt() ?: 8,
            )
        val inputContractVersion = environment["SPLIT_INPUT_CONTRACT_VERSION"]?.takeIf { it.isNotBlank() }?.toInt() ?: 1
        val dispatchLimits = dispatchLimits(manifest)
        val matchingLimitsByLineage =
            matchingDeclarations.associate { declaration ->
                declaration.lineage to matchingLimits(declaration, resultEntries, activeOrders)
            }
        val querySource = environment["EXCHANGE_ORDER_QUERY_SOURCE"] ?: "live"
        require(querySource in setOf("live", "archive")) { "잘못된 주문 조회 원본 설정입니다" }
        return SplitTradingConfiguration(
            topology,
            declaration(topology, TradingServiceRole.FUNDS, manifest.lineage, manifest.markets),
            matchingDeclaration,
            dispatchLimits = dispatchLimits,
            matchingLimits = matchingLimitsByLineage.getValue(matchingDeclaration.lineage),
            deliveryLimits = deliveryLimits,
            resultDeliveryLimits = resultDeliveryLimits,
            inputContractVersion = inputContractVersion,
            matchingDeclarations = matchingDeclarations,
            matchingLimitsByLineage = matchingLimitsByLineage,
            queryRetention = splitQueryRetentionConfiguration(topology, environment, dispatchLimits, inputContractVersion),
            transferBatchEnabled = environment["SPLIT_TRANSFER_BATCH_ENABLED"]?.toBooleanStrict() ?: false,
            archiveQueryEnabled = querySource == "archive",
            resultBatchCompressionEnabled = environment["SPLIT_RESULT_BATCH_COMPRESSION"]?.toBooleanStrict() ?: false,
            compactResultBatchEnabled = environment["SPLIT_COMPACT_RESULT_BATCH"]?.toBooleanStrict() ?: false,
            directResultReads = environment["SPLIT_DIRECT_RESULT_READS"]?.toBooleanStrict() ?: false,
            dispatchBatchCompressionEnabled = environment["SPLIT_DISPATCH_BATCH_COMPRESSION"]?.toBooleanStrict() ?: false,
            compactMarketBatchesEnabled = environment["SPLIT_COMPACT_MARKET_BATCHES"]?.toBooleanStrict() ?: false,
            compactLimitDispatchEnabled = environment["SPLIT_COMPACT_LIMIT_DISPATCH"]?.toBooleanStrict() ?: false,
            compactGtcResult32Enabled = environment["SPLIT_COMPACT_GTC_RESULT_32"]?.toBooleanStrict() ?: false,
            compactGtcAdmission64Enabled = environment["SPLIT_COMPACT_GTC_ADMISSION_64"]?.toBooleanStrict() ?: false,
            previousConfiguration = previous,
        )
    }

    private fun declaration(
        topology: TradingRoleTopology,
        role: TradingServiceRole,
        lineage: ClusterLineage,
        markets: List<TradingMarketContext>,
    ) = TradingRoleDeclaration(
        role,
        lineage,
        topology.fundsManifest.configurationVersion,
        markets,
        topology.assignments
            .filter { assignment -> markets.any { it.market.marketId == assignment.marketId } }
            .associate { it.marketId to it.ownershipEpoch },
    )

    private fun dispatchLimits(manifest: TradingClusterManifest): FundsDispatchLimits {
        val dispatchBytes = environment["SPLIT_MAX_FUNDS_DISPATCH_BYTES"]?.takeIf { it.isNotBlank() }?.toLong()
        val activeBytes = environment["SPLIT_MAX_FUNDS_ACTIVE_BYTES"]?.takeIf { it.isNotBlank() }?.toLong()
        val defaults = FundsDispatchLimits.defaults(manifest)
        if (dispatchBytes == null && activeBytes == null) return defaults
        return FundsDispatchLimits(
            defaults.marketLimits.mapValues { (_, limits) ->
                limits.copy(
                    maxDispatchBytes = dispatchBytes ?: limits.maxDispatchBytes,
                    maxActiveBytes = activeBytes ?: limits.maxActiveBytes,
                )
            },
            defaults.maxDispatchEntries,
            dispatchBytes ?: defaults.maxDispatchBytes,
            defaults.maxActiveOrders,
            activeBytes ?: defaults.maxActiveBytes,
        )
    }

    private fun matchingLimits(
        declaration: TradingRoleDeclaration,
        resultEntries: Int,
        activeOrders: Int,
    ): MatchingIntakeLimits =
        MatchingIntakeLimits(
            declaration.markets.associate {
                it.market.marketId to MarketMatchingIntakeLimits(maxResultEntries = resultEntries, maxActiveOrders = activeOrders)
            },
            maxResultEntries = resultEntries,
            maxActiveOrders = activeOrders,
        )

    private fun required(name: String): String = requireNotNull(environment[name]) { "$name 설정이 필요합니다" }
}
