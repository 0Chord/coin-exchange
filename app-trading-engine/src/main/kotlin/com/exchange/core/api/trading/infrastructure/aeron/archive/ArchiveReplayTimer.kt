package com.exchange.core.api.trading.infrastructure.aeron.archive

internal class ArchiveReplayTimer(
    private val recordReplayStage: ((ArchiveReplayStage, Long) -> Unit)?,
) {
    inline fun <T> time(
        stage: ArchiveReplayStage,
        block: () -> T,
    ): T {
        val record = recordReplayStage ?: return block()
        val started = System.nanoTime()
        return try {
            block()
        } finally {
            record(stage, System.nanoTime() - started)
        }
    }
}
