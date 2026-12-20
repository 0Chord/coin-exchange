package com.exchange.core.api.trading.infrastructure.aeron.recording

const val SPLIT_ARCHIVE_APPLIED_TYPE_ID = 4_059
const val SPLIT_QUERY_REPLAY_STREAM_ID = 19_999
const val SPLIT_QUERY_REPLAY_ALIAS_PREFIX = "split-query-replay-"
const val SPLIT_ARCHIVE_READ_TIMEOUT_MS = 3_000L
private const val ARCHIVE_REPLAY_LOOKAHEAD_BYTES = 256 * 1024L

internal fun archiveReplayTransferThrough(
    consumedThrough: Long,
    appliedThrough: Long,
    durableThrough: Long,
): Long =
    if (appliedThrough > consumedThrough && appliedThrough <= durableThrough &&
        appliedThrough - consumedThrough <= ARCHIVE_REPLAY_LOOKAHEAD_BYTES
    ) {
        appliedThrough
    } else {
        consumedThrough
    }

fun splitArchiveAppliedLabel(
    clusterId: Int,
    memberId: Int,
    topologySha256: String,
): String = "split archive applied $clusterId $memberId $topologySha256"

internal const val TARGET_REPLAY_BYTES = 4 * 1_048_576L
