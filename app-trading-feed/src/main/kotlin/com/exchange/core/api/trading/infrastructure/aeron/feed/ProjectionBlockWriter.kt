package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/** 원본이 충돌하면 차단 사유가 DB에 남을 때까지 원본을 다시 읽지 않는다. */
internal class ProjectionBlockWriter(
    private val store: OrderQueryFeedStore,
    private val running: AtomicBoolean,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun persist(reason: String) {
        while (running.get()) {
            try {
                store.block(reason)
                return
            } catch (failure: Exception) {
                if (!running.get()) return
                logger.warn("주문 조회 차단 기록 재시도: {}", failure.message)
            }
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }
}
