package com.exchange.core.api.config

import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaFundsLedgerPublicationWorker
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaLedgerProducerFactory
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaLedgerPublicationProducerFactory
import com.exchange.core.api.trading.infrastructure.aeron.archive.ArchiveReplayReuseMetrics
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.ArchiveLedgerPublicationSource
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

/** 같은 설정으로 기동한 WAS가 자금 원장 발행을 인계한다. Kafka를 지정하지 않은 WAS에는 발행 작업이 없다. */
@Configuration(proxyBeanMethods = false)
@TradingWasOnly
@ConditionalOnProperty(prefix = "exchange.ledger-publication", name = ["bootstrap-servers"])
class KafkaLedgerPublicationConfig {
    @Bean(initMethod = "start", destroyMethod = "close")
    internal fun kafkaFundsLedgerPublicationWorker(
        archiveNodes: OrderQueryArchiveNodes,
        environment: Environment,
        producerFactories: ObjectProvider<KafkaLedgerProducerFactory>,
    ): KafkaFundsLedgerPublicationWorker {
        require(environment.getProperty("TRADING_GATEWAY_PROTECTION", "local") == "local") {
            "Kafka 원장 발행은 로컬 Archive 보호 설정에서만 사용할 수 있습니다"
        }
        val prefix = "exchange.ledger-publication."
        return KafkaFundsLedgerPublicationWorker(
            bootstrapServers = environment.getRequiredProperty(prefix + "bootstrap-servers"),
            ledgerTopic = environment.getRequiredProperty(prefix + "ledger-topic"),
            positionTopic = environment.getRequiredProperty(prefix + "position-topic"),
            source =
                ArchiveLedgerPublicationSource(
                    configuration = archiveNodes.funds.first().configuration,
                    openSource = { archiveNodes.openFundsSource(replayReuse = ArchiveReplayReuseMetrics()) },
                ),
            newTopics = environment.getProperty(prefix + "new-topics", Boolean::class.java, false),
            producerFactory = producerFactories.ifAvailable ?: KafkaLedgerPublicationProducerFactory,
        )
    }
}
