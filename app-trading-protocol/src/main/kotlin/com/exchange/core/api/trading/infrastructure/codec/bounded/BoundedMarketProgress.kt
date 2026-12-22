package com.exchange.core.api.trading.infrastructure.codec.bounded

data class BoundedMarketProgress(
    val marketId: String,
    val lastAssigned: Long,
    val executedThrough: Long,
    val dispatchIssued: Long? = null,
    val settledResultThrough: Long? = null,
    val settledDispatchThrough: Long? = settledResultThrough,
) {
    init {
        val split = dispatchIssued != null
        require(split == (settledResultThrough != null) && split == (settledDispatchThrough != null)) {
            "분리 정산 진척의 순번이 함께 필요합니다"
        }
        if (dispatchIssued != null && settledResultThrough != null && settledDispatchThrough != null) {
            require(settledDispatchThrough in 0..dispatchIssued && settledResultThrough >= settledDispatchThrough) {
                "정산된 주문·취소 전달 순번이 범위를 벗어났습니다"
            }
        }
    }
}
