package com.exchange.core.api.trading.infrastructure.aeron.archive

import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame

fun interface SplitArchiveSource : AutoCloseable {
    fun read(
        afterPosition: Long,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead

    fun readThrough(
        afterPosition: Long,
        throughPosition: Long,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead = error("이 Archive 원본은 끝 위치를 제한할 수 없습니다")

    override fun close() = Unit
}
