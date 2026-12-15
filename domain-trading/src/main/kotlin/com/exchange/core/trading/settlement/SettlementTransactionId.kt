package com.exchange.core.trading.settlement

import com.exchange.core.common.MarketId
import com.exchange.core.trading.encoding.TradingDigest
import java.util.Base64

/** 구분자나 로컬 시각에 기대지 않는 v1 체결 원장 ID. 기존 64자 한도 안의 ASCII 57자다. */
internal fun settlementTransactionId(
    marketId: MarketId,
    engineSequence: Long,
): String {
    require(engineSequence > 0) { "체결 순번은 양수여야 합니다" }
    val digest =
        TradingDigest.sha256 { output ->
            output.writeInt(0x53544C31)
            output.writeText(marketId.value)
            output.writeLong(engineSequence)
        }
    return "SETTLEMENT:v1:" + settlementEncoder.encodeToString(digest)
}

private val settlementEncoder = Base64.getUrlEncoder().withoutPadding()
