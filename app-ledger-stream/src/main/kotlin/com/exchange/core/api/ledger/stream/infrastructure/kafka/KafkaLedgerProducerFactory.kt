package com.exchange.core.api.ledger.stream.infrastructure.kafka

import org.apache.kafka.clients.producer.Producer

fun interface KafkaLedgerProducerFactory {
    fun open(
        bootstrapServers: String,
        transactionalId: String,
    ): Producer<String, ByteArray>
}
