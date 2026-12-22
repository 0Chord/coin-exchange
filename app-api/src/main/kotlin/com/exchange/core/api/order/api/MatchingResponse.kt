package com.exchange.core.api.order.api

/**
 * matching API 공통 응답.
 *
 * command 하나가 여러 event를 만들 수 있으므로 list로 반환한다.
 *
 * @property events 엔진이 발생시킨 순서대로 변환된 event 목록
 */
data class MatchingResponse(
    val events: List<MatchingEventResponse>,
)
