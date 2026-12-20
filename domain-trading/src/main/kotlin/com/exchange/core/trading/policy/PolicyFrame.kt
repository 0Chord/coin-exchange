package com.exchange.core.trading.policy

class PolicyFrame(
    val action: PolicyAction,
    val lineage: String,
    val changeSeq: Long,
    val changeId: String,
    val previousHash: String,
    val commandHash: String,
    val totalBytes: Int,
    val index: Int = 0,
    val payload: ByteArray = byteArrayOf(),
) {
    companion object {
        const val PART_BYTES = 8 * 1_024
    }
}
