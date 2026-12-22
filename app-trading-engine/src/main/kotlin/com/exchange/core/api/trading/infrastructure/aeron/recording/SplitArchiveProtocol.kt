package com.exchange.core.api.trading.infrastructure.aeron.recording

import io.aeron.archive.client.AeronArchive

const val SPLIT_ARCHIVE_APPLIED_TYPE_ID = 4_059
const val SPLIT_QUERY_RESPONSE_STREAM_ID = 19_998
const val SPLIT_QUERY_RESPONSE_ALIAS = "split-query-control"
const val SPLIT_QUERY_REPLAY_STREAM_ID = 19_999
const val SPLIT_QUERY_REPLAY_ALIAS_PREFIX = "split-query-replay-"
const val SPLIT_ARCHIVE_READ_TIMEOUT_MS = 3_000L
private const val ARCHIVE_REPLAY_LOOKAHEAD_BYTES = 256 * 1024L

/** 조회 세션의 늦은 응답을 클러스터 자체의 Archive 제어 응답과 구분한다. */
fun splitQueryArchiveContext(): AeronArchive.Context =
    AeronArchive
        .Context()
        .controlRequestChannel("aeron:ipc")
        .controlResponseChannel("aeron:ipc?alias=$SPLIT_QUERY_RESPONSE_ALIAS")
        .controlResponseStreamId(SPLIT_QUERY_RESPONSE_STREAM_ID)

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
