package com.exchange.core.api.ledger.stream.infrastructure.kafka

import com.exchange.core.api.ledger.stream.application.model.PreencodedLedgerPublicationFrame
import org.apache.kafka.clients.producer.ProducerRecord

fun interface KafkaPreencodedLedgerRecord {
    fun record(
        frame: PreencodedLedgerPublicationFrame,
        topic: String,
        sourceKey: String,
    ): ProducerRecord<String, ByteArray>
}
