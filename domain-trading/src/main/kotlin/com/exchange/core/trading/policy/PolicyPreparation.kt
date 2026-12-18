package com.exchange.core.trading.policy

data class PolicyPreparation(
    val changeSeq: Long,
    val changeId: String,
    val previousHash: String,
    val commandHash: String,
    val totalBytes: Int,
    val parts: List<String?>,
    val sealed: Boolean,
    val locked: Boolean = false,
)
