package com.exchange.core.api.trading.infrastructure.codec

import com.google.protobuf.CodedInputStream
import com.google.protobuf.Message
import com.google.protobuf.Parser
import com.google.protobuf.WireFormat

/** 전달받은 한 프레임의 구간만 읽는다. 본문 길이로 잘림·이어 붙은 데이터를 구분한다. */
class AdmissionMessageReader(
    private val bytes: ByteArray,
    private val offset: Int,
    private val length: Int,
) {
    val kind: Int

    init {
        AdmissionMessageFormat.verify(
            offset >= 0 && length >= AdmissionMessageFormat.HEADER_LENGTH &&
                length <= AdmissionMessageFormat.MAX_MESSAGE_LENGTH && offset <= bytes.size - length,
            "메시지 구간 또는 전체 길이가 잘못됐습니다",
        )
        val bodyLength = unsignedShort(offset)
        kind = unsignedShort(offset + 2)
        val schema = unsignedShort(offset + 4)
        val version = unsignedShort(offset + 6)
        AdmissionMessageFormat.verify(schema == 87 && version == 2, "지원하지 않는 스키마 또는 버전입니다")
        AdmissionMessageFormat.verify(bodyLength == length - AdmissionMessageFormat.HEADER_LENGTH, "본문 길이와 메시지 구간이 다릅니다")
    }

    private fun unsignedShort(index: Int): Int = (bytes[index].toInt() and 0xFF) or ((bytes[index + 1].toInt() and 0xFF) shl 8)

    internal fun verifyCodeField(fieldNumber: Int) {
        val headerLength = AdmissionMessageFormat.HEADER_LENGTH
        val input = CodedInputStream.newInstance(bytes, offset + headerLength, length - headerLength)
        while (!input.isAtEnd) {
            val tag = input.readTag()
            if (WireFormat.getTagFieldNumber(tag) == fieldNumber) {
                require(WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_VARINT)
                input.readNonNegativeCode()
            } else {
                require(input.skipField(tag))
            }
        }
    }

    internal fun verifyInitialRules(fieldNumber: Int) {
        val start = AdmissionMessageFormat.HEADER_LENGTH
        val input = CodedInputStream.newInstance(bytes, offset + start, length - start)
        var seen = false
        while (!input.isAtEnd) {
            val tag = input.readTag()
            if (WireFormat.getTagFieldNumber(tag) == fieldNumber) {
                require(!seen && WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_LENGTH_DELIMITED)
                seen = true
                input.skipInitialRules()
            } else {
                require(input.skipField(tag))
            }
        }
    }

    fun <T : Message> parse(parser: Parser<T>): T {
        val message = parser.parseFrom(bytes, offset + AdmissionMessageFormat.HEADER_LENGTH, length - AdmissionMessageFormat.HEADER_LENGTH)
        AdmissionMessageFormat.verifyKnownFields(message)
        return message
    }
}
