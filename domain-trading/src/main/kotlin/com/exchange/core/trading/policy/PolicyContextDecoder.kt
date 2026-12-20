package com.exchange.core.trading.policy

import com.exchange.core.trading.request.topology.TradingMarketContext

/** 매수와 매도의 정책이 서로 달라도 이어서 읽도록 최근 두 본문만 보관한다. */
class PolicyContextDecoder {
    @Volatile
    private var latest: PolicyContextTemplate? = null

    @Volatile
    private var preceding: PolicyContextTemplate? = null

    fun decode(bytes: ByteArray): TradingMarketContext {
        require(bytes.size in 4..PolicyCodec.MAX_CONTEXT_BYTES)
        latest?.decodeIfSamePolicy(bytes)?.let { return it }
        preceding?.decodeIfSamePolicy(bytes)?.let { return it }

        val template = PolicyContextTemplate(bytes)
        preceding = latest
        latest = template
        return template.context
    }
}
