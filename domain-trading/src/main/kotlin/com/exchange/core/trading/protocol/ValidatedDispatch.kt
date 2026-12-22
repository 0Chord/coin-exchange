package com.exchange.core.trading.protocol

import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch

/** 같은 apply 호출에서 검사한 원본이다. 외부 메시지나 복구 결과에 붙여 전달하지 않는다. */
internal class ValidatedDispatch private constructor(
    val configuration: MatchingIntakeConfiguration,
    val input: FundsOrderDispatch,
) {
    companion object {
        fun from(
            configuration: MatchingIntakeConfiguration,
            input: FundsOrderDispatch,
        ): ValidatedDispatch {
            MatchingInputValidation.requireValid(configuration, input)
            return ValidatedDispatch(configuration, input)
        }
    }
}
