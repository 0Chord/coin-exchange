package com.exchange.core.api.trading.infrastructure.codec.dispatch

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.google.protobuf.Descriptors.EnumValueDescriptor
import com.google.protobuf.Message

internal object OrderWireChecks {
    private val SHA256 = Regex("[0-9a-f]{64}")

    fun fingerprint(value: String): String = value.also { require(it.matches(SHA256)) { "invalid topology SHA-256" } }

    fun text(value: String): String {
        require(value.isNotBlank() && '\u0000' !in value)
        return AdmissionMessageFormat.text(value)
    }

    fun complete(
        message: Message,
        optional: Set<String> = emptySet(),
    ) {
        require(message.descriptorForType.fields.all { it.name in optional || message.hasField(it) }) {
            "missing split ${message.descriptorForType.name} field"
        }
    }

    fun known(message: Message) {
        AdmissionMessageFormat.verifyKnownFields(message)
        for ((_, value) in message.allFields) {
            fun check(field: Any) {
                when (field) {
                    is Message -> known(field)
                    is EnumValueDescriptor -> require(field.index >= 0) { "unknown split enum" }
                    is String -> text(field)
                }
            }
            if (value is List<*>) value.forEach { check(checkNotNull(it)) } else check(value)
        }
    }
}
