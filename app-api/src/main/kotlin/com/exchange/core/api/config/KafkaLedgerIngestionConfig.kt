package com.exchange.core.api.config

import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaFundsLedgerIngestionWorker
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.persistence.PostgresFundsLedgerIngestionStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

/** 같은 WAS의 검증 DB 저장 또는 기존 Archive 원장 쓰기 전환을 연결한다. */
@Configuration(proxyBeanMethods = false)
@TradingWasOnly
@ConditionalOnProperty(prefix = "exchange.ledger-ingestion", name = ["enabled"], havingValue = "true")
class KafkaLedgerIngestionConfig {
    @Bean(initMethod = "start")
    internal fun kafkaFundsLedgerIngestionWorker(
        environment: Environment,
        query: PostgresOrderQueryStore,
        feed: PostgresOrderQueryFeedStore,
        jdbc: NamedParameterJdbcTemplate,
        archiveNodes: OrderQueryArchiveNodes? = null,
    ): KafkaFundsLedgerIngestionWorker {
        val prefix = "exchange.ledger-ingestion."
        val cutoverThrough = environment.getProperty(prefix + "cutover-through", Long::class.javaObjectType)
        val querySource = environment.getProperty("exchange.order-query.source", "live")
        if (cutoverThrough == null) {
            require(querySource == "live" && !environment.containsProperty("exchange.order-query.consumer-id")) {
                "Kafka 원장 검증 저장을 기존 조회 원본 쓰기와 함께 실행할 수 없습니다"
            }
        } else {
            require(cutoverThrough > 0) { "원장 전환 순번은 양수여야 합니다" }
            require(querySource == "archive" && !environment.getProperty("exchange.order-query.consumer-id").isNullOrBlank()) {
                "Kafka 원장 전환에는 기존 Archive 조회 소비자 설정이 필요합니다"
            }
            require(environment.getProperty("TRADING_GATEWAY_PROTECTION", "local") == "local") {
                "Kafka 원장 전환은 로컬 Archive에서만 사용할 수 있습니다"
            }
        }
        val bootstrapServers = environment.getRequiredProperty(prefix + "bootstrap-servers")
        val ledgerTopic = environment.getRequiredProperty(prefix + "ledger-topic")
        val configuration =
            if (cutoverThrough == null) {
                val fundsProperties =
                    requireNotNull(
                        readOrderQueryNodeProperties(environment).firstOrNull { it["SPLIT_ROLE"] == TradingServiceRole.FUNDS.name },
                    ) {
                        "자금 노드 설정이 필요합니다"
                    }
                SplitClusterSettings(fundsProperties).readConfiguration()
            } else {
                requireNotNull(archiveNodes) { "Kafka 원장 전환에는 기존 Archive 노드 구성이 필요합니다" }
                    .funds
                    .first()
                    .configuration
            }
        val context =
            configuration.topology.fundsManifest.markets
                .single()
        val market = context.market.marketId
        require(query.namespace.markets == setOf(market.value) && query.namespace.fundsLineage == configuration.fundsLineage) {
            "PostgreSQL의 자금 출처 또는 마켓이 원장 설정과 다릅니다"
        }
        val consumerId =
            if (cutoverThrough == null) "kafka-ledger-verification" else environment.getRequiredProperty("exchange.order-query.consumer-id")
        feed.initialize(
            consumerId = consumerId,
            streams = mapOf(market.value to configuration.matchingConfiguration.resultStream(market)),
            contexts = mapOf(market.value to context),
            sourceIdentity = configuration.topologySha256,
            settlementEnabled = cutoverThrough != null,
        )
        return KafkaFundsLedgerIngestionWorker(
            bootstrapServers = bootstrapServers,
            ledgerTopic = ledgerTopic,
            fundsLineage = configuration.fundsLineage,
            store = PostgresFundsLedgerIngestionStore(query, feed, jdbc),
            cutoverThrough = cutoverThrough,
        )
    }
}
