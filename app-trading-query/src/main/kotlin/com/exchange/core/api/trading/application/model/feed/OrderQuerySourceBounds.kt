package com.exchange.core.api.trading.application.model.feed

/** 소스가 보존한 범위다. genesis 증명 없이 빈 DB를 과거 전체 조회로 활성화하지 않는다. */
data class OrderQuerySourceBounds(
    val issued: Long,
    val retiredThrough: Long,
    val completeFromGenesis: Boolean,
) {
    init {
        require(retiredThrough >= 0 && issued >= retiredThrough)
    }
}
