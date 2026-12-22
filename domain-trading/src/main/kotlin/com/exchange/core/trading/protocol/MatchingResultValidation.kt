package com.exchange.core.trading.protocol

import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext

internal object MatchingResultValidation {
    fun requirePrepared(
        validated: ValidatedDispatch,
        result: MatchingResultEnvelope,
        active: ValidatedRestingOrders,
    ) {
        check(result.input === validated.input) { "prepared result belongs to another dispatch" }
        val configuration = validated.configuration
        check(active.configuration === configuration)
        require(configuration.matches(result.stream))
        validateResult(
            configuration.manifest,
            configuration.resultStream(result.input.stream.marketId),
            configuration.stream(result.input.stream.marketId),
            configuration.context(result.input.stream.marketId),
            configuration.limits.maxResultEvents,
            configuration.limits.maxSingleResultBytes,
            result,
            configuration.inputContractVersion,
            active,
        )
    }

    fun requireResult(
        configuration: MatchingIntakeConfiguration,
        result: MatchingResultEnvelope,
    ) {
        require(configuration.matches(result.stream))
        requireResult(
            configuration.manifest,
            configuration.resultStream(result.input.stream.marketId),
            configuration.stream(result.input.stream.marketId),
            configuration.context(result.input.stream.marketId),
            configuration.limits.maxResultEvents,
            configuration.limits.maxSingleResultBytes,
            result,
            configuration.inputContractVersion,
        )
    }

    /** 금융·매칭 역할이 전체 결과의 수학적 관계를 확인하고 체결 이벤트 수를 반환한다. */
    fun requireResult(
        manifest: TradingClusterManifest,
        expectedStream: MatchingResultStream,
        inputStream: FundsDispatchStream,
        context: TradingMarketContext,
        maxResultEvents: Int,
        maxSingleResultBytes: Long,
        result: MatchingResultEnvelope,
        inputContractVersion: Int = 1,
    ): Int =
        validateResult(
            manifest,
            expectedStream,
            inputStream,
            context,
            maxResultEvents,
            maxSingleResultBytes,
            result,
            inputContractVersion,
            null,
        )

    private fun validateResult(
        manifest: TradingClusterManifest,
        expectedStream: MatchingResultStream,
        inputStream: FundsDispatchStream,
        context: TradingMarketContext,
        maxResultEvents: Int,
        maxSingleResultBytes: Long,
        result: MatchingResultEnvelope,
        inputContractVersion: Int,
        active: ValidatedRestingOrders?,
    ): Int {
        require(result.formatVersion == inputContractVersion)
        require(result.stream == expectedStream)
        require(result.eventCount <= maxResultEvents && result.effects.size <= maxResultEvents.toLong() + 1L)
        if (active == null) MatchingInputValidation.requireValid(manifest, context, inputStream, result.input, inputContractVersion)
        require(result.resultSequence >= result.input.dispatchSequence)
        if (inputContractVersion == 1) require(result.resultSequence == result.input.dispatchSequence)
        require(result.engineSequenceBefore in 0 until Long.MAX_VALUE && result.engineSequenceAfter >= result.engineSequenceBefore)
        require(result.canonicalBytes <= maxSingleResultBytes)
        val isExpiration = result.outcome == MatchingOutcome.EXPIRED || result.reason == MatchingNotExecutedReason.EXPIRED
        if (isExpiration) {
            val deadline = requireNotNull(result.input.order.expiresAtEpochMillis)
            require(requireNotNull(result.expiredAtEpochMillis) >= deadline && !result.input.isCancellation)
        } else {
            require(result.expiredAtEpochMillis == null)
        }
        if (result.outcome == MatchingOutcome.EXPIRED) {
            MatchingCancellationValidation.requireExpiration(result, context)
            return 0
        }
        if (result.input.isCancellation) {
            MatchingCancellationValidation.requireCancellation(manifest, context, inputStream, result, inputContractVersion)
            return 0
        }
        require(result.outcome == MatchingOutcome.MATCHED || result.outcome == MatchingOutcome.NOT_EXECUTED)
        MatchingEffectValidation.requireEffects(manifest, context, inputStream, result, inputContractVersion, active)
        val taker = result.effects.first()
        require(taker.beforeQuantity == result.input.order.quantity)
        return when (result.outcome) {
            MatchingOutcome.NOT_EXECUTED -> {
                require(result.reason != null && result.events.isEmpty() && result.effects.size == 1)
                require(
                    result.engineSequenceAfter == result.engineSequenceBefore && taker.afterQuantity == taker.beforeQuantity &&
                        taker.disposition == MatchingOrderDisposition.NOT_EXECUTED,
                )
                0
            }

            MatchingOutcome.MATCHED -> {
                MatchingFillValidation.validate(result, result.input.context, taker)
            }
        }
    }
}
