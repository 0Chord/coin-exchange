package com.exchange.core.matching.result

/** 결과 검증 실패, 같은 명령 ID의 결과 충돌, 같은 주문의 제출 결과 중복 등록을 구분한다. */
class MatchingResultException(
    val reason: Reason,
    message: String,
) : IllegalArgumentException(message) {
    enum class Reason {
        INVALID_RESULT,
        CONTENT_CONFLICT,
        DUPLICATE_SUBMIT,
    }
}
