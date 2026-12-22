package com.exchange.core.api.matching.application

import com.exchange.core.api.matching.application.port.MatchingEventPublisher
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.processor.MarketCommandProcessor
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** 발행에 성공한 뒤에만 후속 작업을 실행한다. 대기 중 인터럽트를 받아도 실행 중인 매칭은 취소하지 않는다. */
class MatchingCoordinator(
    private val processor: MarketCommandProcessor,
    private val publisher: MatchingEventPublisher,
) : MatchingCommandHandler {
    override fun process(
        command: MatchingCommand,
        beforeMatching: (() -> Unit)?,
        afterMatching: (List<MatchingEvent>) -> Unit,
    ): List<MatchingEvent> =
        try {
            processor
                .submit(
                    command = command,
                    beforeMatching = beforeMatching,
                    eventHandler = { events ->
                        publisher.publish(events)
                        afterMatching(events)
                    },
                ).get(3, TimeUnit.SECONDS)
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException(
                "matching command interrupted",
                error,
            )
        }
}
