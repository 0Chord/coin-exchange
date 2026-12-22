package com.exchange.core.trading.request.execution

/** 단일 실행자의 재진입을 막는다. 쓰기 중 실패한 소유자는 다시 열 수 없다. */
internal class TradingWriteGuard {
    private var writing = false
    private var failed = false

    val isBlocked: Boolean get() = writing || failed

    fun block() {
        failed = true
    }

    fun begin() {
        check(!isBlocked) { "차단된 거래 상태를 변경할 수 없습니다" }
        writing = true
    }

    fun checkActive() {
        check(writing && !failed) { "차단된 거래 상태의 쓰기를 계속할 수 없습니다" }
    }

    fun complete() {
        checkActive()
        writing = false
    }

    inline fun <T> mutate(crossinline action: () -> T): T {
        begin()
        try {
            val result = action()
            complete()
            return result
        } catch (failure: Throwable) {
            block()
            throw failure
        }
    }
}
