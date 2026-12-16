package com.exchange.core.api.trading.infrastructure.aeron.settings

import com.exchange.core.api.market.application.model.ConfiguredMarket
import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.market.infrastructure.configuration.MarketSettingsLoader
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.nio.file.Path

internal fun developmentClusterSettings(environment: Map<String, String> = System.getenv()): DevelopmentFundingSettings {
    val serviceRole = TradingServiceRole.parse(environment["TRADING_SERVICE_ROLE"])
    serviceRole.requireRuntimeEnabled()

    fun required(name: String): String = requireNotNull(environment[name]) { "$name 설정이 필요합니다" }
    val boundedManifest =
        environment["FUNDING_BOUNDED_MANIFEST"]?.let { file ->
            val path = Path.of(file)
            require(
                path.isAbsolute &&
                    java.nio.file.Files
                        .size(path) in
                    1..BoundedTradingStateCodec.MAX_MANIFEST_BYTES,
            )
            BoundedTradingStateCodec().decodeManifest(
                java.nio.file.Files
                    .readAllBytes(path),
            )
        }
    return DevelopmentFundingSettings(
        runRoot = Path.of(required("FUNDING_RUN_ROOT")),
        markets =
            boundedManifest?.let { manifest ->
                MarketRegistry(manifest.markets.map { ConfiguredMarket(it.market, it.feePolicySnapshot) })
            }
                ?: MarketSettingsLoader.load(environment),
        basePort = environment["FUNDING_BASE_PORT"]?.toInt() ?: 19700,
        startupTimeoutMs = 60_000,
        memberId = environment["FUNDING_MEMBER_ID"]?.toInt() ?: 0,
        advertisedHost = required("FUNDING_HOST"),
        bindHost = environment["FUNDING_BIND_HOST"] ?: "0.0.0.0",
        clusterMembers = required("FUNDING_MEMBERS"),
        runId = required("FUNDING_RUN_ID"),
        recoverExisting = environment["FUNDING_RECOVER_EXISTING"]?.toBooleanStrict() ?: false,
        boundedManifest = boundedManifest,
        trustedBoundedControl = environment["FUNDING_TRUSTED_BOUNDED_CONTROL"]?.toBooleanStrict() ?: false,
        driverRoot = environment["FUNDING_DRIVER_ROOT"]?.let(Path::of),
        serviceRole = serviceRole,
    )
}
