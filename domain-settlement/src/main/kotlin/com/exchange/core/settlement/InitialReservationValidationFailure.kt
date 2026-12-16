package com.exchange.core.settlement

/** 공개 API의 인자 오류 계약을 유지하면서 기존 예약의 손상을 구분한다. */
class InitialReservationValidationFailure internal constructor(
    failure: IllegalArgumentException,
) : IllegalArgumentException(failure.message, failure)
