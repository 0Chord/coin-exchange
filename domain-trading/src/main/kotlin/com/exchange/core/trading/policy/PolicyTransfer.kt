package com.exchange.core.trading.policy

object PolicyTransfer {
    fun transfer(
        change: TradingPolicyChange,
        abort: Boolean = false,
    ): List<PolicyFrame> {
        val bytes = PolicyCodec.encodeChange(change)
        val hash = PolicyCodec.hash(bytes)

        fun frame(
            action: PolicyAction,
            index: Int = 0,
            payload: ByteArray = byteArrayOf(),
        ) = PolicyFrame(action, change.lineage, change.changeSeq, change.changeId, change.previousHash, hash, bytes.size, index, payload)
        return buildList {
            add(frame(PolicyAction.BEGIN))
            if (abort) {
                add(frame(PolicyAction.ABORT))
            } else {
                for (offset in bytes.indices step PolicyFrame.PART_BYTES) {
                    val end = minOf(bytes.size, offset + PolicyFrame.PART_BYTES)
                    val chunk = bytes.copyOfRange(offset, end)
                    add(frame(PolicyAction.PART, offset / PolicyFrame.PART_BYTES, chunk))
                }
                add(frame(PolicyAction.SEAL))
                add(frame(PolicyAction.COMMIT))
            }
        }
    }
}
