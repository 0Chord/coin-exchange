package com.exchange.core.trading.settlement

/** 공개 API의 인자 오류 계약을 유지하면서 기존 예약의 손상을 구분한다. */
internal class InitialReservationValidationFailure(
    failure: IllegalArgumentException,
) : IllegalArgumentException(failure.message, failure)
