package com.exchange.core.api.trading.infrastructure.aeron.archive

enum class ArchiveReplayStage(
    val field: String,
) {
    LEADER_LOOKUP("leaderLookup"),
    ARCHIVE_CLIENT("archiveClient"),
    RECORDING_LOG("recordingLog"),
    CATALOG_IDENTITY("catalogIdentity"),
    RECORDED_POSITION_RPC("recordedPositionRpc"),
    REPLAY_SPACE("replaySpace"),
    REPLAY_SUBSCRIBE("replaySubscribe"),
    REPLAY_START("replayStart"),
    REPLAY_JOIN("replayJoin"),
    REPLAY_POLL("replayPoll"),
    REPLAY_POLL_WAIT("replayPollWait"),
    REPLAY_STOP("replayStop"),
    FINAL_CHECK("finalCheck"),
}
