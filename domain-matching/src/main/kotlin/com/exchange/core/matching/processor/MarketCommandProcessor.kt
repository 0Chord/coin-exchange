package com.exchange.core.matching.processor

import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.event.MatchingEvent
import java.util.concurrent.CompletableFuture

/**
 * 가변 주문장을 가진 [MatchingEngine]을 같은 마켓에서 동시에 호출하지 않도록
 * 외부 명령을 마켓별 worker에서 직렬 처리하는 경계.
 */
interface MarketCommandProcessor : AutoCloseable {
    /**
     * command 처리를 요청한다.
     *
     * 사전 작업 → 매칭 → [eventHandler]를 같은 마켓 worker에서 실행한다.
     * 모두 성공하면 future에 이벤트 목록을 반환하고, 처리 예외는 실패로 전달한다.
     * 사전 작업 성공 전에는 엔진을 실행하지 않는다. 사전 작업 실패의 복구는 해당 작업의
     * 책임이며, processor가 DB를 롤백하지 않는다.
     *
     * @param command 순서대로 처리할 matching 입력
     * @param beforeMatching 매칭 직전에 같은 worker에서 실행할 함수. null이면 생략한다.
     * @param eventHandler 생성된 event의 저장·발행과 체결 정산 등을 실행하는 후속 처리 함수
     * @return 사전 작업, 매칭과 후속 처리가 모두 끝날 때 완료되는 future
     */
    fun submit(
        command: MatchingCommand,
        beforeMatching: (() -> Unit)? = null,
        eventHandler: (List<MatchingEvent>) -> Unit = {},
    ): CompletableFuture<List<MatchingEvent>>
}
