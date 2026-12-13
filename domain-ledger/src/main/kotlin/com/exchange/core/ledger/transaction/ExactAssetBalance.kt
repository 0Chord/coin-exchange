package com.exchange.core.ledger.transaction

import com.exchange.core.common.AssetId
import java.math.BigInteger

/** 중간 합계가 Long 범위를 넘은 자산만 이후 항목도 BigInteger로 합산한다. */
internal class ExactAssetBalance(
    val assetId: AssetId,
) {
    private var total = 0L
    private var largeTotal: BigInteger? = null

    fun add(delta: Long) {
        val large = largeTotal
        if (large != null) {
            largeTotal = large.add(BigInteger.valueOf(delta))
            return
        }

        val next = total + delta
        if (additionOverflows(total, delta, next)) {
            largeTotal = BigInteger.valueOf(total).add(BigInteger.valueOf(delta))
        } else {
            total = next
        }
    }

    fun toBigInteger(): BigInteger = largeTotal ?: BigInteger.valueOf(total)

    fun longValueExact(): Long = largeTotal?.longValueExact() ?: total

    fun requireBalanced() {
        val balanced = largeTotal?.let { it.signum() == 0 } ?: (total == 0L)
        require(balanced) { "ledger transaction must balance for asset ${assetId.value}" }
    }
}
