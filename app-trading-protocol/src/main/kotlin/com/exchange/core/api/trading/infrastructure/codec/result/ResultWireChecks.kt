package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.google.protobuf.Message

internal object ResultWireChecks {
    private val SHA256 = Regex("[0-9a-f]{64}")

    fun complete(
        message: Message,
        optional: Set<String> = emptySet(),
    ) {
        require(message.descriptorForType.fields.all { it.name in optional || (!it.isRepeated && message.hasField(it)) }) {
            "missing result ${message.descriptorForType.name} field"
        }
    }

    fun text(value: String): String = AdmissionMessageFormat.text(value).also { require(it.isNotBlank() && '\u0000' !in it) }

    fun fingerprint(value: String): String = value.also { require(it.matches(SHA256)) }
}
