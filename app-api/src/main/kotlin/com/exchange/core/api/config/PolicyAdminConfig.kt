package com.exchange.core.api.config

import com.exchange.core.api.market.api.PolicyAuthentication
import com.exchange.core.api.market.application.PolicyAdminUseCase
import com.exchange.core.api.market.application.PolicyAdminUseCaseImpl
import com.exchange.core.api.market.application.port.PolicyConfigurationPlanner
import com.exchange.core.api.market.application.port.PolicyDelivery
import com.exchange.core.api.market.infrastructure.persistence.MarketConfigurationDatabaseSettings
import com.exchange.core.api.market.infrastructure.persistence.PostgresPolicyStore
import com.exchange.core.trading.policy.PolicyAssignment
import com.exchange.core.trading.policy.TradingPolicyRelease
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

@Configuration(proxyBeanMethods = false)
@TradingWasOnly
@ConditionalOnProperty(name = ["exchange.policy-admin.enabled"], havingValue = "true")
class PolicyAdminConfig {
    @Bean
    fun policyAuthentication(environment: Environment) =
        PolicyAuthentication(environment.getRequiredProperty("exchange.policy-admin.operators"))

    @Bean
    fun policyWriterSettings(environment: Environment): MarketConfigurationDatabaseSettings {
        val keys = listOf("FUNDING_MARKET_DB_URL", "FUNDING_MARKET_DB_USER", "FUNDING_MARKET_DB_PASSWORD")
        return MarketConfigurationDatabaseSettings.from(keys.associateWith { environment.getRequiredProperty(it) })
    }

    @Bean
    @DependsOnDatabaseInitialization
    fun postgresPolicyStore(
        environment: Environment,
        @Qualifier("policyLineage") lineage: String,
        @Qualifier("policyAssignments") assignments: List<PolicyAssignment>,
        seed: TradingPolicyRelease,
        writer: MarketConfigurationDatabaseSettings,
        planner: ObjectProvider<PolicyConfigurationPlanner>,
    ): PostgresPolicyStore {
        val user = environment.getProperty("exchange.policy-admin.relay-user")
        val password = environment.getProperty("exchange.policy-admin.relay-password")
        require((user == null) == (password == null))
        val relay =
            if (user != null && password != null) {
                MarketConfigurationDatabaseSettings.from(
                    mapOf(
                        "FUNDING_MARKET_DB_URL" to environment.getRequiredProperty("FUNDING_MARKET_DB_URL"),
                        "FUNDING_MARKET_DB_USER" to user,
                        "FUNDING_MARKET_DB_PASSWORD" to password,
                    ),
                )
            } else {
                writer
            }
        val venue = environment.getProperty("exchange.policy-admin.venue", lineage)
        return PostgresPolicyStore(writer, venue, lineage, relay, planner.ifAvailable).apply { initialize(seed, assignments) }
    }

    @Bean
    fun policyAdminUseCase(store: PostgresPolicyStore): PolicyAdminUseCase = PolicyAdminUseCaseImpl(store)

    @Bean(destroyMethod = "close")
    fun policyAdminWorker(
        store: PostgresPolicyStore,
        delivery: PolicyDelivery,
    ): ScheduledExecutorService {
        val logger = LoggerFactory.getLogger(PolicyAdminConfig::class.java)
        val worker =
            Executors.newSingleThreadScheduledExecutor(
                Thread
                    .ofPlatform()
                    .daemon()
                    .name("policy-outbox")
                    .factory(),
            )
        var failed = false
        worker.scheduleWithFixedDelay(
            {
                try {
                    store.relay(delivery)
                    failed = false
                } catch (error: Exception) {
                    if (!failed) logger.warn("정책 발송을 재시도합니다 ({})", error.javaClass.simpleName)
                    failed = true
                }
            },
            0,
            500,
            TimeUnit.MILLISECONDS,
        )
        return worker
    }
}
