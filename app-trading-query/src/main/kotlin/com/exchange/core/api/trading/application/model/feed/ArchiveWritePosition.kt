package com.exchange.core.api.trading.application.model.feed

/** 직전에 커밋을 확인한 위치다. 다른 수집기가 먼저 진행한 경우에는 더 앞선 DB 위치도 허용한다. */
data class ArchiveWritePosition(
    val sourceIdentity: String,
    val consumerId: String,
    val revision: Long,
    val admissions: Long,
    val matches: Map<String, Long>,
    val settlements: Map<String, Long>,
    val financial: Map<String, Long>,
    val ledger: Long,
) {
    constructor(sourceIdentity: String, progress: OrderQueryFeedProgress, ledger: Long) : this(
        sourceIdentity,
        progress.consumerId,
        progress.appliedRevision,
        progress.admissionThrough,
        progress.matchingThrough.toMap(),
        progress.settlementThrough.toMap(),
        progress.financialThrough.toMap(),
        ledger,
    )

    fun wentBackFrom(previous: ArchiveWritePosition): Boolean {
        require(consumerId == previous.consumerId && sourceIdentity == previous.sourceIdentity)
        require(matches.keys == previous.matches.keys)
        require(settlements.keys == previous.settlements.keys)
        require(financial.keys == previous.financial.keys)
        val behind =
            admissions < previous.admissions || ledger < previous.ledger ||
                matches.any { (market, through) -> through < previous.matches.getValue(market) } ||
                settlements.any { (market, through) -> through < previous.settlements.getValue(market) } ||
                financial.any { (market, through) -> through < previous.financial.getValue(market) }
        require(behind || revision >= previous.revision) { "조회 순번은 유지된 채 적용 revision만 후퇴했습니다" }
        return behind
    }
}
