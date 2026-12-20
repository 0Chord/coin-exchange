package com.exchange.core.api.trading.application.port

/** 쓰기 잠금을 얻은 시점에 동일한 소비자의 저장 위치가 이미 관찰한 위치보다 뒤에 있다. */
class ArchivePositionRegressedException(
    cause: Throwable? = null,
) : RuntimeException("Archive 조회 저장 위치가 후퇴했습니다", cause)
