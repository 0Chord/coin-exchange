package com.exchange.core.trading.history

import com.exchange.core.matching.result.MatchingCommandResult
import com.exchange.core.trading.settlement.OrderSettlementCandidate
import java.time.Instant

/** 최초 처리의 불변 결과다. 이후 maker 체결로 달라진 현재 예약과는 구분한다. */
class TradingCompletion internal constructor(
    val admission: AdmissionRecord,
    val executionId: String,
    val occurredAt: Instant,
    val matchingResult: MatchingCommandResult,
    val settlement: OrderSettlementCandidate,
)
