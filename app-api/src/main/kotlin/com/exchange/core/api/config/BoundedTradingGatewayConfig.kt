package com.exchange.core.api.config

import com.exchange.core.api.order.application.BoundedTradingOrderUseCase
import com.exchange.core.api.order.application.BoundedTradingOrderUseCaseImpl
import com.exchange.core.api.order.application.NewMarketAdmission
import com.exchange.core.api.order.application.port.BoundedTradingOrderGateway
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.gateway.SplitFundsGatewayTransport
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.HttpOrderRecoveryGate
import com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded.BoundedAeronGateway
import com.exchange.core.api.trading.infrastructure.aeron.identity.BoundedExecutionIdentity
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.recovery.gate.RecoveryDurabilityGate
import com.exchange.core.api.trading.infrastructure.recovery.protection.SplitRecoveryDurabilityGate
import com.exchange.core.trading.request.topology.ClusterLineage
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.nio.file.Files
import java.nio.file.Path

/** 주문은 자금 엔진에 전달하고 조회와 같은 funds lineage를 사용한다. */
@Configuration(proxyBeanMethods = false)
@TradingWasOnly
class BoundedTradingGatewayConfig {
    @Bean
    internal fun boundedTradingOrderUseCase(
        gateway: BoundedTradingOrderGateway,
        archiveNodes: ObjectProvider<OrderQueryArchiveNodes>,
        archiveWorker: ObjectProvider<ArchiveOrderQueryFeedWorker>,
    ): BoundedTradingOrderUseCase {
        val configuration =
            archiveNodes.ifAvailable
                ?.funds
                ?.first()
                ?.configuration ?: return BoundedTradingOrderUseCaseImpl(gateway)
        if (configuration.previousConfiguration == null) return BoundedTradingOrderUseCaseImpl(gateway)
        val manifest = configuration.topology.fundsManifest
        val admission =
            NewMarketAdmission(
                originalMarkets =
                    configuration.genesisConfiguration.topology.fundsManifest.markets
                        .map { it.market.marketId },
                configuredMarkets = manifest.markets.map { it.market.marketId },
                version = manifest.configurationVersion,
                verifiedVersion = { archiveWorker.ifAvailable?.verifiedConfigurationVersion },
            )
        return BoundedTradingOrderUseCaseImpl(gateway, admission::allows)
    }

    @Bean
    internal fun tradingGatewayShutdown(
        gateway: BoundedAeronGateway,
        context: ApplicationContext,
    ): TradingGatewayShutdown = TradingGatewayShutdown(gateway, context)

    @Bean(name = ["boundedAeronGateway"], destroyMethod = "close")
    internal fun boundedAeronGateway(
        gates: ObjectProvider<RecoveryDurabilityGate>,
        liveRecovery: ObjectProvider<HttpOrderRecoveryGate>,
        source: Environment,
        namespace: OrderQueryNamespace,
    ): BoundedAeronGateway {
        val environment = boundedGatewayEnvironment(source)
        val protection = environment["TRADING_GATEWAY_PROTECTION"] ?: "local"
        require(protection in setOf("local", "remote", "split-remote"))
        val settings = AeronGatewaySettings.from(environment)
        val requiresRecoveryReady = source.getProperty("exchange.order-query.require-recovery-ready", Boolean::class.java, false)
        require(!requiresRecoveryReady || source.getProperty("exchange.order-query.source", "live") == "live") {
            "복구 대사 승인으로 접수를 제한하는 설정은 실시간 조회 모드에서 사용합니다"
        }
        val splitProtection =
            if (protection == "split-remote") {
                require(source.getProperty("exchange.order-query.source") == "archive")
                requireNotNull(gates.ifUnique as? SplitRecoveryDurabilityGate) { "분리 외부 보호 설정이 없습니다" }
            } else {
                null
            }
        val recoveryGate =
            if (requiresRecoveryReady) {
                require(namespace.markets.size == 1) { "복구 접수 보호는 단일 마켓 설정이 필요합니다" }
                requireNotNull(liveRecovery.ifAvailable) { "복구 접수 보호는 exchange.order-query.consumer-id 설정이 필요합니다" }
            } else {
                splitProtection?.orderGate
            }

        fun gateway(
            protectedLineage: ClusterLineage? = null,
            durabilityGate: RecoveryDurabilityGate? = null,
        ) = BoundedAeronGateway(
            settings,
            protectedLineage,
            durabilityGate,
            commandEncoder = { correlationId, command ->
                SplitFundsGatewayTransport.encodeCommand(correlationId, command)
            },
            cancelEncoder = SplitFundsGatewayTransport.Companion::encodeCancellation,
            recoveryGate = recoveryGate,
            openTransport = { receive ->
                SplitFundsGatewayTransport(settings, namespace.fundsLineage, receive, onCancellation = receive.cancellation)
            },
        )
        if (protection == "local") return gateway()
        if (splitProtection != null) return gateway(namespace.fundsLineage, splitProtection)
        val file = Path.of(requireNotNull(environment["TRADING_GATEWAY_BOUNDED_MANIFEST"]))
        val codec = BoundedTradingStateCodec()
        require(file.isAbsolute && Files.size(file) in 1..BoundedTradingStateCodec.MAX_MANIFEST_BYTES)
        val manifest = codec.decodeManifest(Files.readAllBytes(file))
        require(manifest.schemaSha256 == BoundedExecutionIdentity.schemaSha256) {
            "gateway wire schema differs from bounded manifest"
        }
        require(manifest.lineage == namespace.fundsLineage) { "gateway manifest differs from order query funds lineage" }
        return gateway(
            manifest.lineage,
            requireNotNull(gates.ifUnique) {
                "remote protection requires a configured recovery durability gate"
            },
        )
    }
}
