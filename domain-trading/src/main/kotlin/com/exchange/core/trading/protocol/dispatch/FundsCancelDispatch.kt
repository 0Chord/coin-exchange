package com.exchange.core.trading.protocol.dispatch

import com.exchange.core.trading.request.RequestToken

/** 취소의 정체성과 최초 대상 입력을 공통 전달 순서와 구분한다. */
data class FundsCancelDispatch(
    val cancelId: String,
    val requestToken: RequestToken,
    val cancelSequence: Long,
    val targetInputSequence: Long,
)
