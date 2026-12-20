package com.exchange.core.api.config

import com.exchange.core.api.market.application.port.PolicyDelivery
import com.exchange.core.api.market.infrastructure.configuration.InitialTradingPolicyLoader
import com.exchange.core.api.market.infrastructure.persistence.MarketConfigurationDatabaseSettings
import com.exchange.core.api.market.infrastructure.persistence.PostgresMarketConfigurationStore
import com.exchange.core.api.market.infrastructure.persistence.PostgresPolicyStore
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.infrastructure.aeron.market.AeronPolicyDelivery
import com.exchange.core.api.trading.infrastructure.aeron.market.AppliedTradingConfigurations
import com.exchange.core.api.trading.infrastructure.aeron.market.TradingConfigurationPlanner
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.trading.policy.PolicyAssignment
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.TradingPolicyRelease
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

@Configuration(proxyBeanMethods = false)
@TradingWasOnly
@ConditionalOnExpression("\${exchange.policy-admin.enabled:false} or \${exchange.policy-publication.enabled:false}")
internal class PolicyBootstrapConfig {
    @Bean("policyFundsNodes")
    fun policyFundsNodes(
        environment: Environment,
        namespace: OrderQueryNamespace,
        archiveNodes: ObjectProvider<OrderQueryArchiveNodes>,
    ): List<SplitTradingNodeSettings> {
        val nodes =
            archiveNodes.ifAvailable?.funds
                ?: readOrderQueryNodeProperties(environment)
                    .filter { it["SPLIT_ROLE"] == TradingServiceRole.FUNDS.name }
                    .map { SplitClusterSettings(it).node() }
        require(nodes.isNotEmpty() && nodes.all { it.role == TradingServiceRole.FUNDS && it.resultDeliveryEnabled })
        require(nodes.map { it.configuration.topologySha256 }.distinct().size == 1)
        require(nodes.first().configuration.fundsLineage == namespace.fundsLineage)
        return nodes
    }

    @Bean("policyLineage")
    fun policyLineage(namespace: OrderQueryNamespace): String = PolicyTopology.lineage(namespace.fundsLineage)

    @Bean("policyAssignments")
    fun policyAssignments(
        @Qualifier("policyFundsNodes") nodes: List<SplitTradingNodeSettings>,
    ): List<PolicyAssignment> {
        val topology = nodes.first().configuration.topology
        return PolicyTopology.assignments(topology.fundsManifest, topology.assignments)
    }

    @Bean
    @DependsOnDatabaseInitialization
    @ConditionalOnProperty(name = ["exchange.policy-admin.enabled"], havingValue = "true")
    fun initialTradingPolicy(
        @Qualifier("policyFundsNodes") nodes: List<SplitTradingNodeSettings>,
        writer: MarketConfigurationDatabaseSettings,
    ): TradingPolicyRelease {
        val loader = InitialTradingPolicyLoader(PostgresMarketConfigurationStore(writer))
        return loader.load(nodes.first().configuration.topology)
    }

    @Bean
    fun policyConfigurationPlanner(
        @Qualifier("policyFundsNodes") nodes: List<SplitTradingNodeSettings>,
        environment: Environment,
    ) = TradingConfigurationPlanner(nodes.first().configuration, environment.getProperty("TRADING_GATEWAY_PROTECTION") == "split-remote")

    @Bean(initMethod = "start", destroyMethod = "close")
    @DependsOnDatabaseInitialization
    fun appliedTradingConfigurations(
        @Qualifier("policyFundsNodes") nodes: List<SplitTradingNodeSettings>,
        store: PostgresPolicyStore,
        planner: TradingConfigurationPlanner,
    ) = AppliedTradingConfigurations(nodes.first().configuration, store, planner::next)

    @Bean
    @ConditionalOnProperty(name = ["exchange.policy-admin.enabled"], havingValue = "true")
    fun policyDelivery(
        configurations: AppliedTradingConfigurations,
        store: PostgresPolicyStore,
        readiness: ObjectProvider<MarketPublicationReadiness>,
        @Qualifier("policyFundsNodes") nodes: List<SplitTradingNodeSettings>,
        environment: Environment,
    ): PolicyDelivery {
        val configuration = nodes.first().configuration
        val privateKey =
            environment.getProperty("TRADING_POLICY_PRIVATE_KEY")
                ?: environment.getRequiredProperty("exchange.policy-admin.private-key")
        val publicKey = requireNotNull(configuration.policyPublicKey) { "정책 검증용 공개 키가 필요합니다" }
        val endpoints = nodes.map { it.endpoint(false).copy(egressEndpoint = "${it.transport.advertisedHost}:0") }
        val matching =
            configuration.matchingDeclarations.associate { declaration ->
                declaration.lineage to
                    nodes.map {
                        it.endpoint(true, declaration.lineage).copy(egressEndpoint = "${it.transport.advertisedHost}:0")
                    }
            }
        return AeronPolicyDelivery(
            endpoints,
            configuration.fundsLineage,
            configuration.topologySha256,
            privateKey,
            publicKey,
            configurations = configurations,
            active = store::active,
            matching = matching,
            ready = { readiness.ifAvailable?.ready(it) == true },
        )
    }
}
