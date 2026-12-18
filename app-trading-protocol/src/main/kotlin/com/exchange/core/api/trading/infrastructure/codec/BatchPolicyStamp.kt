package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.trading.request.topology.PolicyStamp
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import java.util.HexFormat

/** 첫 주문과 정책의 모든 필드가 같을 때만 나머지 주문의 지문을 32바이트씩 보낸다. */
internal object BatchPolicyStamp {
    const val HASH_BYTES = 32
    private val hex = HexFormat.of()

    fun canShare(
        first: PolicyStamp?,
        next: PolicyStamp?,
    ): Boolean {
        if (first == null || next == null) return first === next
        return first.configurationVersion == next.configurationVersion && first.policyVersion == next.policyVersion &&
            first.marketRevision == next.marketRevision && first.memberRevision == next.memberRevision &&
            first.tierId == next.tierId && first.assigned == next.assigned && first.scheduleId == next.scheduleId &&
            first.releaseHash == next.releaseHash && first.configurationHash == next.configurationHash
    }

    fun writeHash(
        output: CodedOutputStream,
        stamp: PolicyStamp,
    ) = output.writeRawBytes(hex.parseHex(stamp.termsHash))

    fun readWithHash(
        input: CodedInputStream,
        first: PolicyStamp,
    ): PolicyStamp = first.copy(termsHash = hex.formatHex(input.readRawBytes(HASH_BYTES)))
}
