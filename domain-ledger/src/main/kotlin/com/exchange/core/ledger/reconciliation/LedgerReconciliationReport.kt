package com.exchange.core.ledger.reconciliation

/** MATCHED는 읽은 자금 기록이 일치한다는 뜻이다. 거래 재개 여부는 호출자가 결정한다. */
data class LedgerReconciliationReport(
    val scope: LedgerReconciliationScope,
    val status: ReconciliationStatus,
    val accounts: List<ReconciliationAccount> = emptyList(),
    val differences: List<ReconciliationDifference> = emptyList(),
    val failure: ReconciliationFailure? = null,
    val detail: String? = null,
) {
    companion object {
        internal fun from(
            scope: LedgerReconciliationScope,
            accounts: List<ReconciliationAccount>,
            problems: List<ReconciliationDifference>,
        ): LedgerReconciliationReport {
            val ordered = accounts.sortedWith(compareBy({ it.userId.value }, { it.assetId.value }))
            val differences = problems.toMutableList()
            for (account in ordered) account.collectDifferences(differences)
            differences.sortWith(compareBy({ it.userId?.value ?: "" }, { it.assetId?.value ?: "" }, { it.item.name }, { it.source ?: "" }))
            val status =
                when {
                    differences.isNotEmpty() -> ReconciliationStatus.MISMATCHED
                    ordered.isEmpty() -> ReconciliationStatus.EMPTY
                    else -> ReconciliationStatus.MATCHED
                }
            return LedgerReconciliationReport(scope, status, ordered, differences)
        }
    }
}
