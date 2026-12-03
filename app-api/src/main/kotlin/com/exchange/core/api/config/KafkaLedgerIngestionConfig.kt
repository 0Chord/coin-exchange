package com.exchange.core.api.config

import com.exchange.core.api.trading.infrastructure.aeron.readSplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.kafka.KafkaFundsLedgerIngestionWorker
import com.exchange.core.api.trading.infrastructure.persistence.PostgresFundsLedgerIngestionStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
import com.exchange.core.trading.TradingServiceRole
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

/** 검증용 WAS는 기존 초기화 설정과 데이터소스를 사용해 Kafka 원장만 저장한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "exchange.ledger-ingestion", name = ["enabled"], havingValue = "true")
class KafkaLedgerIngestionConfig {
    @Bean(initMethod = "start")
    internal fun kafkaFundsLedgerIngestionWorker(
        environment: Environment,
        query: PostgresOrderQueryStore,
        feed: PostgresOrderQueryFeedStore,
        jdbc: NamedParameterJdbcTemplate,
    ): KafkaFundsLedgerIngestionWorker {
        val querySource = environment.getProperty("exchange.order-query.source", "live")
        require(querySource == "live" && !environment.containsProperty("exchange.order-query.consumer-id")) {
            "Kafka 원장 검증 저장을 기존 조회 원본 쓰기와 함께 실행할 수 없습니다"
        }
        val prefix = "exchange.ledger-ingestion."
        val bootstrapServers = environment.getRequiredProperty(prefix + "bootstrap-servers")
        val ledgerTopic = environment.getRequiredProperty(prefix + "ledger-topic")
        val fundsProperties =
            requireNotNull(readOrderQueryNodeProperties(environment).firstOrNull { it["SPLIT_ROLE"] == TradingServiceRole.FUNDS.name }) {
                "자금 노드 설정이 필요합니다"
            }
        val configuration = readSplitTradingConfiguration(fundsProperties)
        val context =
            configuration.topology.fundsManifest.markets
                .single()
        val market = context.market.marketId
        require(query.namespace.markets == setOf(market.value) && query.namespace.fundsLineage == configuration.fundsLineage) {
            "검증 DB의 자금 출처 또는 마켓이 원장 설정과 다릅니다"
        }
        feed.initialize(
            consumerId = "kafka-ledger-verification",
            streams = mapOf(market.value to configuration.matchingConfiguration.resultStream(market)),
            contexts = mapOf(market.value to context),
            sourceIdentity = configuration.topologySha256,
        )
        return KafkaFundsLedgerIngestionWorker(
            bootstrapServers = bootstrapServers,
            ledgerTopic = ledgerTopic,
            fundsLineage = configuration.fundsLineage,
            store = PostgresFundsLedgerIngestionStore(query, feed, jdbc),
        )
    }
}
