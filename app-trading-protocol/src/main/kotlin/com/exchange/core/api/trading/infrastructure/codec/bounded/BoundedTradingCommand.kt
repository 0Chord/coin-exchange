package com.exchange.core.api.trading.infrastructure.codec.bounded

import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderType
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.execution.ExecuteAdmission

/** 버전 3은 명시적으로 선택한다. 기존 버전 2 요청을 새 요청 token에 다시 대응시키지 않는다. */
sealed interface BoundedTradingCommand {
    data class Initialize(
        val manifest: ByteArray,
    ) : BoundedTradingCommand

    data class Admit(
        val token: RequestToken,
        val intent: OrderIntent,
        val allowLimitIoc: Boolean = false,
        val allowLimitFok: Boolean = false,
    ) : BoundedTradingCommand {
        init {
            require(!allowLimitIoc || (intent.orderType == OrderType.LIMIT && intent.timeInForce == TimeInForce.IOC))
            require(!allowLimitFok || (intent.orderType == OrderType.LIMIT && intent.timeInForce == TimeInForce.FOK))
        }
    }

    data class Acknowledge(
        val userId: UserId,
        val channel: Int,
        val epoch: Long,
        val through: Long,
    ) : BoundedTradingCommand

    data class Rotate(
        val userId: UserId,
        val channel: Int,
        val expectedEpoch: Long,
    ) : BoundedTradingCommand

    data class Execution(
        val command: ExecuteAdmission,
    ) : BoundedTradingCommand

    data class Funding(
        val command: DevelopmentBalanceCommandPayload,
    ) : BoundedTradingCommand

    data class Quarantine(
        val incidentPosition: Long,
        val reason: String,
    ) : BoundedTradingCommand

    data object Progress : BoundedTradingCommand
}
