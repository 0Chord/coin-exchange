package com.exchange.core.api.config

import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.JndiDataSourceAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.XADataSourceAutoConfiguration
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration
import org.springframework.context.EnvironmentAware
import org.springframework.core.env.Environment

internal const val MARKET_DATA_DELIVERY_ONLY = "exchange.market-data.delivery-only"

internal fun marketDataDeliveryOnly(environment: Environment): Boolean =
    environment.getProperty(MARKET_DATA_DELIVERY_ONLY, "false").equals("true", ignoreCase = true)

@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnProperty(name = [MARKET_DATA_DELIVERY_ONLY], havingValue = "false", matchIfMissing = true)
internal annotation class TradingWasOnly

/** 공개 전달 모드에서 애플리케이션 구성보다 먼저 Boot의 저장소 자동 설정을 제외한다. */
internal class MarketDataDeliveryAutoConfigurationFilter :
    AutoConfigurationImportFilter,
    EnvironmentAware {
    private lateinit var environment: Environment

    override fun setEnvironment(environment: Environment) {
        this.environment = environment
    }

    override fun match(
        autoConfigurationClasses: Array<out String?>,
        autoConfigurationMetadata: AutoConfigurationMetadata,
    ): BooleanArray {
        if (!marketDataDeliveryOnly(environment)) return BooleanArray(autoConfigurationClasses.size) { true }
        return BooleanArray(autoConfigurationClasses.size) { autoConfigurationClasses[it] !in tradingAutoConfigurations }
    }

    private val tradingAutoConfigurations =
        setOf(
            DataSourceAutoConfiguration::class.java.name,
            JndiDataSourceAutoConfiguration::class.java.name,
            XADataSourceAutoConfiguration::class.java.name,
            FlywayAutoConfiguration::class.java.name,
            KafkaAutoConfiguration::class.java.name,
        )
}
