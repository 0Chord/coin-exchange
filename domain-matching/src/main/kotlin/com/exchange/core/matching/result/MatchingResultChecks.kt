package com.exchange.core.matching.result

internal fun requireCommandId(commandId: String) {
    requireResult(commandId.isNotBlank(), "내부 명령 ID가 비어 있습니다")
}

internal fun requireResult(
    valid: Boolean,
    message: String,
) {
    if (!valid) invalidResult(message)
}

internal fun invalidResult(message: String): Nothing = throw MatchingResultException(MatchingResultException.Reason.INVALID_RESULT, message)

internal fun exactAdd(
    left: Long,
    right: Long,
): Long =
    try {
        Math.addExact(left, right)
    } catch (_: ArithmeticException) {
        invalidResult("수량 또는 순번의 정수 범위를 넘었습니다")
    }
