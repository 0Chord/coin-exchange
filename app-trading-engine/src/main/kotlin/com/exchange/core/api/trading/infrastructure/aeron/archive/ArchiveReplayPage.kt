package com.exchange.core.api.trading.infrastructure.aeron.archive

import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import io.aeron.archive.client.AeronArchive

/** 소비자에게 노출하기 전에 리더와 녹화 세션을 다시 검증할 한 페이지. */
internal class ArchiveReplayPage(
    private val window: ArchiveReplayWindow,
    private val previous: ArchiveFrameBoundary?,
    private val lookahead: Boolean,
    private val channel: ArchiveReplayChannel,
) {
    private val previousReplay = if (lookahead) channel.activeReplay else null
    private val previousConsume = previousReplay?.consumeThrough ?: window.from
    private val previousTransfer = previousReplay?.transferThrough ?: window.from
    private val frames = ArrayList<RecordedApplicationFrame>()
    private var followed = false
    private var next: ArchiveFrameBoundary? = null

    fun collect(
        client: AeronArchive,
        replayReuse: ArchiveReplayReuseMetrics?,
        disconnected: (Exception) -> Boolean,
    ) {
        if (window.from == window.bound) return
        val reusable = if (replayReuse != null && replayReuse.fallbackReason == null) window.identity else null
        if (reusable == null) {
            next = replay(client)
            return
        }

        try {
            next = replay(client, reusable)
            followed = true
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            if (Thread.currentThread().isInterrupted || disconnected(failure)) throw failure
            checkNotNull(replayReuse).fallbackReason = failure.message ?: failure.javaClass.simpleName
            retryWithFreshReplay(client, failure)
        }
    }

    private fun replay(
        client: AeronArchive,
        reusable: ReplayIdentity? = null,
    ): ArchiveFrameBoundary? =
        channel.replay(
            client,
            window.identity.recordingId,
            window.from,
            window.bound,
            initialTerm = previous?.frame?.leadershipTermId,
            reusable = reusable,
            transferThrough = if (reusable == null) window.bound else window.transferThrough,
        ) { frame ->
            if (frame is RecordedApplicationFrame) frames.add(frame)
        }

    private fun retryWithFreshReplay(
        client: AeronArchive,
        failure: Exception,
    ) {
        try {
            channel.closeActiveReplay()
        } catch (cleanup: Exception) {
            if (cleanup is InterruptedException) Thread.currentThread().interrupt()
            if (cleanup !== failure) failure.addSuppressed(cleanup)
            throw failure
        }
        frames.clear()
        try {
            next = replay(client)
        } catch (retry: Exception) {
            if (retry !== failure) retry.addSuppressed(failure)
            throw retry
        }
    }

    fun recordMetrics(replayReuse: ArchiveReplayReuseMetrics?) {
        if (!followed) return
        val from = window.from
        val bound = window.bound
        val transferThrough = window.transferThrough
        val metrics = checkNotNull(replayReuse)
        metrics.verifiedPages.increment()
        metrics.verifiedApplicationFrames.add(frames.size.toLong())
        metrics.verifiedPayloadBytes.add(frames.sumOf { it.bytes.size.toLong() })
        val consumedThrough = next?.frame?.position ?: from
        metrics.verifiedLogSpanBytes.add(consumedThrough - from)
        if (lookahead && transferThrough > bound) {
            metrics.lookaheadOfferedPages.increment()
            metrics.lookaheadOfferedWindowBytes.add(transferThrough - bound)
        }
        if (previousReplay != null && channel.activeReplay === previousReplay) {
            val used = minOf(consumedThrough, previousTransfer) - maxOf(from, previousConsume)
            if (used > 0L) metrics.previouslyOfferedBytesConsumed.add(used)
        }
    }

    fun applyTo(
        leader: ArchiveLeader,
        consume: (RecordedApplicationFrame) -> Unit,
    ): ArchiveFrontier? {
        val boundary = next ?: previous ?: return null
        for (frame in frames) {
            try {
                consume(frame)
            } catch (failure: Exception) {
                throw IllegalArgumentException("Archive 위치 ${frame.position} 반영 실패", failure)
            }
        }
        return ArchiveFrontier(window.identity, leader.aeron, boundary)
    }
}
