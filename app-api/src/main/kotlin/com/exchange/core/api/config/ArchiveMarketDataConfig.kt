package com.exchange.core.api.config

import com.exchange.core.api.market.infrastructure.configuration.parseLegacyAssetScales
import com.exchange.core.api.marketdata.application.VerifiedMarketCatalogSource
import com.exchange.core.api.marketdata.application.port.PublicMarketCatalogSource
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.MarketCatalogPublicationGuard
import com.exchange.core.api.trading.infrastructure.aeron.feed.PublicOrderBookWorker
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.recovery.protection.SplitRecoveryDurabilityGate
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

@Configuration(proxyBeanMethods = false)
@TradingWasOnly
internal class ArchiveMarketDataConfig {
    @Bean
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "archive")
    @ConditionalOnProperty(name = ["exchange.market-data.redis-publisher"], havingValue = "true")
    internal fun archiveMarketCatalogSource(
        archiveNodes: OrderQueryArchiveNodes,
        feed: ArchiveOrderQueryFeedWorker,
        publication: MarketCatalogPublicationGuard,
        environment: Environment,
    ): PublicMarketCatalogSource {
        val configuration = archiveNodes.funds.first().configuration
        return VerifiedMarketCatalogSource(
            sourceIdentity = configuration.topologySha256,
            manifest = configuration.topology.fundsManifest,
            genesis =
                configuration.previousConfiguration
                    ?.genesisConfiguration
                    ?.topology
                    ?.fundsManifest,
            legacyScales = parseLegacyAssetScales(environment.getProperty("exchange.market-data.legacy-asset-scales")),
            verifiedVersion = { feed.verifiedConfigurationVersion },
            publication = publication,
        )
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "archive")
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["order-book-enabled"], havingValue = "true")
    internal fun publicOrderBookWorkers(
        namespace: OrderQueryNamespace,
        archiveNodes: OrderQueryArchiveNodes,
        protection: ObjectProvider<SplitRecoveryDurabilityGate>,
    ): PublicOrderBooks {
        val configuration = archiveNodes.funds.first().configuration
        val markets =
            configuration.topology.fundsManifest.markets
                .map { it.market.marketId.value }
                .toSet()
        require(namespace.fundsLineage == configuration.fundsLineage && namespace.markets == markets) {
            "공개 호가의 원본 계보 또는 마켓 설정이 조회 설정과 다릅니다"
        }
        val gate = protection.ifAvailable
        require(gate == null || markets.size == 1) { "외부 복원 보호의 공개 호가는 단일 마켓에서만 지원합니다" }
        val protectedThrough =
            if (gate == null) {
                null
            } else {
                {
                    val ready = gate.orderGate.current.verdict.status == OrderQueryRecoveryStatus.READY
                    if (ready) gate.cut?.matching?.appliedThrough else null
                }
            }
        val workers =
            archiveNodes.matchingByLineage.map { (lineage, nodes) ->
                PublicOrderBookWorker(
                    nodes.first().configuration,
                    newSource = { archiveNodes.openMatchingSource(lineage, protectedThrough) },
                )
            }
        return PublicOrderBooks(workers)
    }
}
