package com.exchange.core.api.trading.infrastructure.aeron.archive

import io.aeron.archive.client.AeronArchive
import io.aeron.cluster.RecordingLog

internal data class OpenRecordingLog(
    val client: AeronArchive,
    val memberId: Int,
    val term: Long,
    val fileKey: Any,
    val log: RecordingLog,
)
