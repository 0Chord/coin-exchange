package com.exchange.core.api.trading.infrastructure.aeron.gateway.access

/** 이전 세션 해제를 확인할 수 없어 재접속으로 처리하면 안 된다. */
internal class GatewayTransportReleaseFailure(
    cause: Throwable,
) : IllegalStateException("Aeron 게이트웨이 연결을 해제하지 못했습니다", cause)
