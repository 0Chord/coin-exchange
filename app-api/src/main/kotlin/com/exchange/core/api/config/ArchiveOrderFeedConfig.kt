package com.exchange.core.api.config

import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.market.AppliedTradingConfigurations
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.persistence.PostgresBalanceProjection
import com.exchange.core.api.trading.infrastructure.recovery.protection.SplitRecoveryDurabilityGate
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

@Configuration(proxyBeanMethods = false)
@TradingWasOnly
internal class ArchiveOrderFeedConfig {
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "archive")
    internal fun archiveOrderQueryFeedWorker(
        feed: OrderQueryFeedStore,
        namespace: OrderQueryNamespace,
        environment: Environment,
        balances: PostgresBalanceProjection,
        archiveNodes: OrderQueryArchiveNodes,
        protection: ObjectProvider<SplitRecoveryDurabilityGate>,
        applied: ObjectProvider<AppliedTradingConfigurations>,
    ): ArchiveOrderQueryFeedWorker {
        val configuration = archiveNodes.funds.first().configuration
        val registry = applied.ifAvailable
        return ArchiveOrderQueryFeedWorker(
            store = feed,
            namespace = namespace,
            consumerId = environment.getRequiredProperty("exchange.order-query.consumer-id"),
            configuration = configuration,
            fundsSource = archiveNodes.openFundsSource(),
            matchingSources = archiveNodes.matchingByLineage.keys.associateWith { archiveNodes.openMatchingSource(it) },
            applyBalances = { active -> balances.hasPendingPage() && balances.applyNextPage(active.topology.fundsManifest.markets) },
            currentConfiguration = registry?.let { it::current },
            protection = protection.ifAvailable,
        )
    }

    @Bean
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "archive")
    internal fun orderQueryArchiveNodes(environment: Environment): OrderQueryArchiveNodes {
        val nodeProperties = readOrderQueryNodeProperties(environment)
        require(nodeProperties.size >= 2)
        val nodes = nodeProperties.map { SplitClusterSettings(it).node() }
        require(nodes.all { it.resultDeliveryEnabled && it.configuration.archiveQueryEnabled })
        require(nodes.map { it.configuration.resultTopologySha256 }.distinct().size == 1) { "Archive 역할의 배치 설정이 다릅니다" }
        require(nodes.map { it.transport.driverDirectory }.distinct().size == nodes.size) { "Archive 멤버 드라이버 경로가 겹칩니다" }
        require(nodes.map { it.transport.clusterDirectory }.distinct().size == nodes.size) { "Archive 멤버 기록 경로가 겹칩니다" }
        val funds = nodes.filter { it.role == TradingServiceRole.FUNDS }
        val matching = nodes.filter { it.role == TradingServiceRole.MATCHING }
        require(funds.isNotEmpty() && matching.isNotEmpty()) { "자금·매칭 Archive 설정을 모두 지정해야 합니다" }
        return OrderQueryArchiveNodes(funds = funds, matching = matching)
    }
}
