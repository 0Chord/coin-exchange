package com.exchange.core.api.config

import com.exchange.core.api.market.infrastructure.configuration.parseLegacyAssetScales
import com.exchange.core.api.marketdata.application.VerifiedMarketCatalogSource
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalog
import com.exchange.core.api.marketdata.application.port.PublicMarketCatalogSource
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.MarketCatalogPublicationGuard
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.feed.PublicOrderBookWorker
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.market.AppliedTradingConfigurations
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
        val legacyScales = parseLegacyAssetScales(environment.getProperty("exchange.market-data.legacy-asset-scales"))

        fun source(configuration: SplitTradingConfiguration) =
            VerifiedMarketCatalogSource(
                sourceIdentity = configuration.topologySha256,
                manifest = configuration.topology.fundsManifest,
                genesis =
                    configuration.previousConfiguration
                        ?.genesisConfiguration
                        ?.topology
                        ?.fundsManifest,
                legacyScales = legacyScales,
                verifiedVersion = { feed.verifiedConfigurationVersion },
                publication = publication,
            )
        val boot = source(archiveNodes.funds.first().configuration)
        return object : PublicMarketCatalogSource {
            override val enabled = boot.enabled

            private var verified: SplitTradingConfiguration? = null
            private var active = boot

            @Synchronized
            private fun current(): VerifiedMarketCatalogSource? {
                val target = feed.verifiedConfiguration ?: return null
                if (verified !== target) {
                    active = source(target)
                    verified = target
                }
                return active
            }

            override fun read(): PublicMarketCatalog? = current()?.read()

            override fun supportsPrevious(catalog: PublicMarketCatalog): Boolean {
                val target = feed.verifiedConfiguration ?: return false
                val version = catalog.configurationVersion.toLong()
                val manifest = target.topology.fundsManifest
                val ids = manifest.configurationMarkets[version] ?: return false
                return version < manifest.configurationVersion &&
                    ids.map { it.value }.toSet() == catalog.markets.map { it.marketId }.toSet()
            }

            override fun publishIfCurrent(
                catalog: PublicMarketCatalog,
                publish: () -> Unit,
            ) {
                current()?.publishIfCurrent(catalog, publish)
            }
        }
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "archive")
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["order-book-enabled"], havingValue = "true")
    internal fun publicOrderBookWorkers(
        namespace: OrderQueryNamespace,
        archiveNodes: OrderQueryArchiveNodes,
        protection: ObjectProvider<SplitRecoveryDurabilityGate>,
        applied: ObjectProvider<AppliedTradingConfigurations>,
    ): PublicOrderBooks {
        val configuration = archiveNodes.funds.first().configuration
        val markets =
            configuration.topology.fundsManifest.markets
                .map { it.market.marketId.value }
                .toSet()
        val registry = applied.ifAvailable
        val expected = namespace.markets
        require(
            namespace.fundsLineage == configuration.fundsLineage && (
                expected == markets ||
                    registry?.current()?.topology?.fundsManifest?.configurationMarkets?.values?.any { ids ->
                        ids.map { it.value }.toSet() == expected
                    } == true
            ),
        ) {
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
                    currentConfiguration = registry?.let { it::current },
                )
            }
        return PublicOrderBooks(workers)
    }
}
