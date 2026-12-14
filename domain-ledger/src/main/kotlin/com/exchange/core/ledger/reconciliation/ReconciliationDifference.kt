package com.exchange.core.ledger.reconciliation

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import java.math.BigInteger

/** 금액 차이는 실제 DB 값에서 비교 기준을 뺀 값이다. 누락/손상은 0으로 꾸미지 않는다. */
data class ReconciliationDifference(
    val item: ReconciliationItem,
    val userId: UserId? = null,
    val assetId: AssetId? = null,
    val expected: BigInteger? = null,
    val actual: BigInteger? = null,
    val source: String? = null,
    val reason: String? = null,
) {
    val delta: BigInteger? get() = if (expected != null && actual != null) actual - expected else null
}
