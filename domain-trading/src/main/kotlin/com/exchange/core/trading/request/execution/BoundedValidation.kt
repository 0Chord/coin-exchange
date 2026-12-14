package com.exchange.core.trading.request.execution

internal inline fun <T> validateBoundedStage(
    reason: TradingInvariantReason,
    stage: TradingExecutionPhase,
    action: () -> T,
): T =
    try {
        action()
    } catch (failure: TradingInvariantViolation) {
        throw failure
    } catch (_: IllegalArgumentException) {
        throw TradingInvariantViolation(reason, stage)
    } catch (_: IllegalStateException) {
        throw TradingInvariantViolation(reason, stage)
    }
