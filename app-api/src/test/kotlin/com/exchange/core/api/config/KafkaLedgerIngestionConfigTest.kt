package com.exchange.core.api.config

import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaFundsLedgerIngestionWorker
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
import com.exchange.core.trading.request.topology.ClusterLineage
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.BeanCreationException
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class KafkaLedgerIngestionConfigTest {
    @Test
    fun `검증 저장 설정이 없으면 원장 저장 작업을 등록하지 않는다`() {
        AnnotationConfigApplicationContext().use { context ->
            context.environment = MockEnvironment()
            context.register(KafkaLedgerIngestionConfig::class.java)
            context.refresh()

            assertTrue(context.getBeansOfType(KafkaFundsLedgerIngestionWorker::class.java).isEmpty())
        }
    }

    @ParameterizedTest
    @CsvSource("archive, false", "live, true")
    fun `기존 원장 쓰기가 켜진 WAS에는 Kafka 저장 작업을 시작하지 않는다`(
        source: String,
        sourceConsumer: Boolean,
    ) {
        val environment =
            MockEnvironment()
                .withProperty("exchange.ledger-ingestion.enabled", "true")
                .withProperty("exchange.order-query.source", source)
        if (sourceConsumer) environment.setProperty("exchange.order-query.consumer-id", "existing")
        val dataSource = DriverManagerDataSource()
        val jdbc = NamedParameterJdbcTemplate(dataSource)
        val namespace = OrderQueryNamespace(ClusterLineage(41, 42), setOf("BTC-USDT"))
        val query = PostgresOrderQueryStore(namespace, jdbc, DataSourceTransactionManager(dataSource))
        val feed = PostgresOrderQueryFeedStore(query, jdbc)
        AnnotationConfigApplicationContext().use { context ->
            context.environment = environment
            context.beanFactory.registerSingleton("jdbc", jdbc)
            context.beanFactory.registerSingleton("query", query)
            context.beanFactory.registerSingleton("feed", feed)
            context.register(KafkaLedgerIngestionConfig::class.java)

            val failure = assertFailsWith<BeanCreationException> { context.refresh() }
            assertEquals("Kafka 원장 검증 저장을 기존 조회 원본 쓰기와 함께 실행할 수 없습니다", failure.mostSpecificCause.message)
        }
    }
}
