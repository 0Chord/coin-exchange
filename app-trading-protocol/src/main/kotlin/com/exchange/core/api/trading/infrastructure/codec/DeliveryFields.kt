package com.exchange.core.api.trading.infrastructure.codec

import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.FieldDescriptor

internal class DeliveryFields(
    private val type: Descriptor,
    private val kind: String,
) {
    private var seen = 0L
    private var counts: IntArray? = null

    fun find(number: Int): FieldDescriptor {
        if (number in 1..type.fieldCount) {
            val candidate = type.getField(number - 1)
            if (candidate.number == number) return candidate
        }
        return requireNotNull(type.findFieldByNumber(number)) { "unknown $kind field" }
    }

    fun requireUnique(field: FieldDescriptor) {
        require(first(field.index)) { "duplicate $kind field" }
        field.realContainingOneof?.let {
            require(first(type.fieldCount + it.index)) { "duplicate $kind oneof" }
        }
    }

    fun requireWithin(
        field: FieldDescriptor,
        limit: Int,
    ) {
        require(increment(field.index) <= limit) { "$kind repeated field exceeds bound" }
    }

    private fun first(index: Int): Boolean {
        if (index >= Long.SIZE_BITS) return increment(index) == 1
        val bit = 1L shl index
        if (seen and bit != 0L) return false
        seen = seen or bit
        return true
    }

    private fun increment(index: Int): Int {
        val occurrences = counts ?: IntArray(type.fieldCount + type.realOneofCount).also { counts = it }
        return ++occurrences[index]
    }
}
