package com.exchange.core.api.ledger.stream.infrastructure.kafka

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationFrame
import org.apache.kafka.clients.producer.ProducerRecord

fun interface KafkaLedgerFrameEncoder {
    fun encode(
        frame: LedgerPublicationFrame,
        topic: String,
        sourceKey: String,
    ): ProducerRecord<String, ByteArray>?
}
