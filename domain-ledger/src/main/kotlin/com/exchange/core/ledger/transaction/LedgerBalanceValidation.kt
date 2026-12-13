package com.exchange.core.ledger.transaction

import com.exchange.core.common.AssetId

/** 예약과 현물 체결은 자산이 최대 두 개라서 자산별 맵 없이 차변과 대변의 차이를 계산한다. */
internal fun requireBalancedPostings(postings: List<LedgerPosting>) {
    require(postings.isNotEmpty()) { "ledger transaction postings must not be empty" }
    val firstAsset = postings.first().assetId
    var secondAsset: AssetId? = null
    var firstTotal = 0L
    var secondTotal = 0L

    for (index in postings.indices) {
        val posting = postings[index]
        val isFirst = posting.assetId == firstAsset
        if (!isFirst) {
            if (secondAsset == null) secondAsset = posting.assetId
            if (posting.assetId != secondAsset) return validateAllAssets(postings)
        }
        val total = if (isFirst) firstTotal else secondTotal
        val delta = posting.signedAmount()
        val next = total + delta
        if (additionOverflows(total, delta, next)) return validateAllAssets(postings)
        if (isFirst) firstTotal = next else secondTotal = next
    }

    require(firstTotal == 0L) { "ledger transaction must balance for asset ${firstAsset.value}" }
    if (secondAsset != null) {
        require(secondTotal == 0L) { "ledger transaction must balance for asset ${secondAsset.value}" }
    }
}

/** 세 번째 자산이나 합산 오버플로를 만나면 처음부터 다시 계산해 최초 불일치 자산을 보고한다. */
private fun validateAllAssets(postings: List<LedgerPosting>) {
    val balances = linkedMapOf<AssetId, ExactAssetBalance>()
    for (posting in postings) {
        val balance = balances.getOrPut(posting.assetId) { ExactAssetBalance(posting.assetId) }
        balance.add(posting.signedAmount())
    }
    balances.values.forEach { it.requireBalanced() }
}

/** 같은 부호의 두 값을 더한 뒤 결과의 부호가 바뀌면 Long 범위를 넘은 것이다. */
internal fun additionOverflows(
    total: Long,
    delta: Long,
    sum: Long,
): Boolean = ((total xor sum) and (delta xor sum)) < 0L
