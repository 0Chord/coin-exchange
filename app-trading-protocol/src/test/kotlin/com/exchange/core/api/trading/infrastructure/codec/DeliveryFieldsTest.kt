package com.exchange.core.api.trading.infrastructure.codec

import com.google.protobuf.DescriptorProtos.DescriptorProto
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto
import com.google.protobuf.Descriptors.FileDescriptor
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith

class DeliveryFieldsTest {
    @Test
    fun `필드 번호가 건너뛰거나 64개를 넘겨도 일반 필드와 oneof 중복을 구분한다`() {
        val message = DescriptorProto.newBuilder().setName("Wide").addOneofDecl(OneofDescriptorProto.newBuilder().setName("choice"))
        for (number in 1..67) {
            val field =
                FieldDescriptorProto
                    .newBuilder()
                    .setName("field_$number")
                    .setNumber(if (number == 67) 100 else number)
                    .setType(FieldDescriptorProto.Type.TYPE_INT64)
            if (number >= 66) field.oneofIndex = 0
            message.addField(field)
        }
        val file =
            FileDescriptorProto
                .newBuilder()
                .setName("wide.proto")
                .setSyntax("proto3")
                .addMessageType(message)
                .build()
        val fields = DeliveryFields(FileDescriptor.buildFrom(file, emptyArray()).messageTypes.single(), "result")
        for (number in 1..66) fields.requireUnique(fields.find(number))
        assertFailsWith<IllegalArgumentException> { fields.requireUnique(fields.find(65)) }
        assertFailsWith<IllegalArgumentException> { fields.find(67) }
        val alternative = fields.find(100)
        assertFailsWith<IllegalArgumentException> { fields.requireUnique(alternative) }
    }
}
