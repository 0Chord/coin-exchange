package com.exchange.core.trading.history

import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.trading.admission.OrderAdmissionInput
import java.time.Instant

/** 당시 서버 문맥과 최초 업무 결과. 거절을 보관해도 원장을 발행했다는 뜻은 아니다. */
class AdmissionRequestRecord internal constructor(
    val requestId: String,
    val order: OrderAdmissionInput,
    val market: MarketDefinition,
    val feePolicySnapshot: TradingFeePolicySnapshot,
    val ledgerTransactionId: String,
    val occurredAt: Instant,
    val result: AdmissionDecision,
)
