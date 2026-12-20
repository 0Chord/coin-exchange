package com.exchange.core.api.trading.infrastructure.aeron.gateway.access

import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryVerdict
import com.exchange.core.api.trading.application.port.OrderQueryRecoveryListener

/** 수집 작업의 판정 변경과 주문 Gateway의 비차단 전송에 순서를 부여한다. */
class HttpOrderRecoveryGate(
    val protectTokenChanges: Boolean = false,
) : OrderQueryRecoveryListener {
    class State(
        val verdict: OrderQueryRecoveryVerdict,
        private val fundsLeadershipTermId: Long?,
    ) {
        fun isReadyFor(leadershipTermId: Long?): Boolean =
            verdict.status == OrderQueryRecoveryStatus.READY &&
                leadershipTermId != null && leadershipTermId == fundsLeadershipTermId

        val refusalReason: String
            get() =
                when (verdict.status) {
                    OrderQueryRecoveryStatus.BLOCKED -> "RECOVERY_BLOCKED"
                    else -> "RECOVERY_IN_PROGRESS"
                }
    }

    @Volatile
    var current = State(OrderQueryRecoveryVerdict(OrderQueryRecoveryStatus.RECOVERING), null)
        private set

    private var closed = false

    override val verdict: OrderQueryRecoveryVerdict get() = current.verdict

    override fun publish(
        verdict: OrderQueryRecoveryVerdict,
        fundsLeadershipTermId: Long?,
    ) {
        synchronized(this) {
            if (!closed) current = State(verdict, fundsLeadershipTermId)
        }
    }

    /** 같은 임기로 재개하더라도 이전에 대기하던 요청은 거절한다. */
    fun tryOffer(
        approved: State,
        transport: BoundedGatewayTransport,
        offer: () -> Long?,
    ): Long? =
        synchronized(this) {
            if (current !== approved || !approved.isReadyFor(transport.leadershipTermId)) {
                return@synchronized null
            }
            offer()
        }

    override fun close() {
        synchronized(this) {
            closed = true
            if (current.verdict.status != OrderQueryRecoveryStatus.BLOCKED) {
                val unavailable = OrderQueryRecoveryVerdict(OrderQueryRecoveryStatus.BLOCKED, OrderQueryRecoveryFailure.SOURCE_UNAVAILABLE)
                current = State(unavailable, null)
            }
        }
    }
}
