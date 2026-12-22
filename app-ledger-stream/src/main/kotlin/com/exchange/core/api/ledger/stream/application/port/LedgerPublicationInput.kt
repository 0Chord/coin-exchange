package com.exchange.core.api.ledger.stream.application.port

interface LedgerPublicationInput : AutoCloseable {
    /** 현재 발행 세대가 끝나면 다음 세대가 열리기 전에 선행 읽기를 종료한다. */
    fun withReplay(
        target: LedgerReplayTarget,
        consume: (LedgerReplay) -> Unit,
    )
}
