package com.exchange.core.api.config

import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaFundsLedgerPublicationWorker
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanCreationException
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.mock.env.MockEnvironment
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class KafkaLedgerPublicationConfigTest {
    @Test
    fun `브로커를 지정하지 않으면 Archive 설정 없이 발행 구성을 읽고 작업을 등록하지 않는다`() {
        AnnotationConfigApplicationContext().use { context ->
            context.environment = MockEnvironment()
            context.register(KafkaLedgerPublicationConfig::class.java)
            context.refresh()

            assertTrue(context.getBeansOfType(KafkaFundsLedgerPublicationWorker::class.java).isEmpty())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["remote", "split-remote"])
    fun `외부 복구 보호 모드에서는 로컬 Archive만 확인하는 발행 작업을 시작하지 않는다`(protection: String) {
        AnnotationConfigApplicationContext().use { context ->
            context.environment =
                MockEnvironment()
                    .withProperty("TRADING_GATEWAY_PROTECTION", protection)
                    .withProperty("exchange.ledger-publication.bootstrap-servers", "localhost:9092")
            context.beanFactory.registerSingleton("archiveNodes", OrderQueryArchiveNodes(funds = emptyList(), matching = emptyList()))
            context.register(KafkaLedgerPublicationConfig::class.java)

            val failure = assertFailsWith<BeanCreationException> { context.refresh() }
            assertEquals("Kafka 원장 발행은 로컬 Archive 보호 설정에서만 사용할 수 있습니다", failure.mostSpecificCause.message)
        }
    }
}
