package com.exchange.core.trading.request.execution

sealed class ExecutionReply {
    data class Applied(
        val receipt: ExecutionReceipt,
    ) : ExecutionReply()

    data object AlreadyPassed : ExecutionReply()
}
