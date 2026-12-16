package com.exchange.core.api.matching.infrastructure.persistence

import com.exchange.core.api.matching.application.port.MatchingEventStore
import com.exchange.core.matching.event.MatchingEvent
import jakarta.transaction.Transactional
import tools.jackson.databind.ObjectMapper

/** 한 명령의 이벤트는 같은 트랜잭션에 저장한다. 마켓과 엔진 순번이 겹치면 전체 저장을 취소한다. */
open class JpaMatchingEventStore(
    private val repository: MatchingEventRepository,
    private val objectMapper: ObjectMapper,
) : MatchingEventStore {
    @Transactional
    override fun append(events: List<MatchingEvent>) {
        if (events.isEmpty()) return
        val entities =
            events.map { event ->
                val payload = MatchingEventPayloadMapper.from(event)
                MatchingEventEntity.of(payload, objectMapper.writeValueAsString(payload))
            }
        repository.saveAll(entities)
    }
}
