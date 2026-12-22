package com.exchange.core.matching.result

/** 검증을 마친 불변 결과. 발급한 상태의 같은 마켓 순번에서만 처음 등록할 수 있다. */
class PreparedMatchingRegistration internal constructor(
    private val ownerToken: Any,
    internal val baseSequence: Long,
    internal val result: MatchingCommandResult,
) {
    internal fun belongsTo(token: Any): Boolean = ownerToken === token
}
