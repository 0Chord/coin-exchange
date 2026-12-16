package com.exchange.core.api.ledger.stream.infrastructure.kafka

import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringSerializer

object KafkaLedgerPublicationProducerFactory : KafkaLedgerProducerFactory {
    /** 분개 묶음의 최대 크기 외에 Kafka 키와 헤더가 차지하는 공간도 필요하다. */
    override fun open(
        bootstrapServers: String,
        transactionalId: String,
    ): Producer<String, ByteArray> =
        KafkaProducer(
            mapOf(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers,
                ProducerConfig.TRANSACTIONAL_ID_CONFIG to transactionalId,
                ProducerConfig.ACKS_CONFIG to "all",
                ProducerConfig.BATCH_SIZE_CONFIG to 128 * 1024,
                ProducerConfig.COMPRESSION_TYPE_CONFIG to "lz4",
                ProducerConfig.MAX_REQUEST_SIZE_CONFIG to (FundsLedgerBatch.MAX_CANONICAL_BYTES + 64 * 1024).toInt(),
                ProducerConfig.MAX_BLOCK_MS_CONFIG to 5_000,
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG to 5_000,
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG to 10_000,
            ),
            StringSerializer(),
            ByteArraySerializer(),
        )
}
