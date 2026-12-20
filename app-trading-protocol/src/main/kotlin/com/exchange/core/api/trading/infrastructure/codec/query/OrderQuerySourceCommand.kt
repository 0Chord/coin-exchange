package com.exchange.core.api.trading.infrastructure.codec.query

/** 조회 제어만 schema90으로 구분한다. 큰 원문은 기존 검증된 단일 frame 그대로 반환한다. */
sealed interface OrderQuerySourceCommand {
    data object Describe : OrderQuerySourceCommand

    data class Read(
        val consumerId: String,
        val market: String?,
        val from: Long,
    ) : OrderQuerySourceCommand

    data class Acknowledge(
        val consumerId: String,
        val market: String?,
        val through: Long,
    ) : OrderQuerySourceCommand

    sealed interface Settlement : OrderQuerySourceCommand {
        val consumerId: String
        val market: String
    }

    data class ReadSettlements(
        override val consumerId: String,
        override val market: String,
        val fromSequence: Long,
    ) : Settlement

    data class AcknowledgeSettlements(
        override val consumerId: String,
        override val market: String,
        val through: Long,
    ) : Settlement

    sealed interface Recovery : OrderQuerySourceCommand {
        val consumerId: String
    }

    data class ReadLedger(
        override val consumerId: String,
        val sequence: Long,
    ) : Recovery

    data class AckLedger(
        override val consumerId: String,
        val through: Long,
    ) : Recovery

    data class DescribeRecovery(
        override val consumerId: String,
        val offset: Int = 0,
    ) : Recovery
}
