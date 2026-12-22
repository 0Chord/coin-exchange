package com.exchange.core.trading.funding.state

/** receipts는 자금에 적용한 전체 순서다. 복원 뒤에도 같은 FIFO 회수를 재현한다. */
class FundsResultRecoveryState(
    val limits: FundsResultLimits,
    streams: List<FundsResultStreamRecovery>,
    receipts: List<FundsResultReceipt>,
    val receiptBytes: Long,
) {
    val streams: List<FundsResultStreamRecovery> = java.util.List.copyOf(streams)
    val receipts: List<FundsResultReceipt> = java.util.List.copyOf(receipts)
}
