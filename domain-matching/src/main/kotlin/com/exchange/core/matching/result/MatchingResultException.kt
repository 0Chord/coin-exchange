package com.exchange.core.matching.result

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
