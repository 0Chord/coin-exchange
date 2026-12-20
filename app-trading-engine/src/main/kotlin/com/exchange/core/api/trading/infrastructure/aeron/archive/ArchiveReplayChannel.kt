package com.exchange.core.api.trading.infrastructure.aeron.archive

import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedClusterFrame
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedControlFrame
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedReplayCollector
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_QUERY_REPLAY_ALIAS_PREFIX
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_QUERY_REPLAY_STREAM_ID
import com.exchange.core.api.trading.infrastructure.aeron.recording.TARGET_REPLAY_BYTES
import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import io.aeron.Aeron
import io.aeron.Counter
import io.aeron.Image
import io.aeron.Subscription
import io.aeron.archive.client.AeronArchive
import io.aeron.archive.client.ArchiveException
import io.aeron.driver.Configuration
import io.aeron.logbuffer.FrameDescriptor
import io.aeron.logbuffer.LogBufferDescriptor
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal class ArchiveReplayChannel(
    private val timeoutMs: Long,
    private val targetReplayBytes: Long,
    private val replayReuse: ArchiveReplayReuseMetrics?,
    private val timer: ArchiveReplayTimer,
) {
    var activeReplay: ActiveReplay? = null
        private set

    fun restrictTo(through: Long) {
        if (activeReplay?.let { through < it.transferThrough } == true) closeActiveReplay()
    }

    fun replay(
        archive: AeronArchive,
        recordingId: Long,
        from: Long,
        through: Long,
        initialTerm: Long? = null,
        verifyTerms: Boolean = true,
        reusable: ReplayIdentity? = null,
        transferThrough: Long = through,
        onFrame: (RecordedClusterFrame) -> Unit,
    ): ArchiveFrameBoundary? {
        val aeron = archive.context().aeron()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var last: RecordedClusterFrame? = null
        var lastControlBytes: ByteArray? = null
        val collector =
            RecordedReplayCollector(
                from,
                through,
                retainFrames = false,
                maximumMessageBytes = FrameDescriptor.computeMaxMessageLength(TradingAeronRuntime.TERM_LENGTH_BYTES),
                allowLeadershipChanges = verifyTerms,
                allowTermPadding = true,
                initialLeadershipTermId = initialTerm,
            ) { frame, buffer, offset, length, _ ->
                last = frame
                lastControlBytes =
                    if (frame is RecordedControlFrame) {
                        ByteArray(length).also { buffer.getBytes(offset, it) }
                    } else {
                        null
                    }
                onFrame(frame)
            }

        fun readPage(image: Image) {
            val target = if (verifyTerms) targetReplayBytes else TARGET_REPLAY_BYTES
            while (image.position() < through && collector.lastCompletedPosition - from < target) {
                val fragments = image.boundedPoll(collector::onFragment, through, 32)
                collector.failure?.let { throw IllegalArgumentException(it) }
                if (fragments == 0) {
                    if (image.isEndOfStream) {
                        throw SplitArchiveContinuityException("확정된 끝 위치보다 앞에서 Archive 재생이 종료됐습니다")
                    }
                    check(!image.isClosed) { "Archive 재생 연결이 닫혔습니다" }
                    timer.time(ArchiveReplayStage.REPLAY_POLL_WAIT) { waitForReplay(deadline) }
                }
                check(System.nanoTime() - deadline < 0L) { "Archive 재생 시간이 초과했습니다" }
            }
        }

        if (reusable == null) {
            timer.time(ArchiveReplayStage.REPLAY_SPACE) { waitForReplaySpace(aeron, deadline) }
            val (sessionId, replayChannel) = replayDestination(aeron)
            val subscription =
                timer.time(ArchiveReplayStage.REPLAY_SUBSCRIBE) { aeron.addSubscription(replayChannel, SPLIT_QUERY_REPLAY_STREAM_ID) }
            subscription.use {
                val replayId =
                    timer.time(ArchiveReplayStage.REPLAY_START) {
                        archive.startReplay(recordingId, from, through - from, replayChannel, SPLIT_QUERY_REPLAY_STREAM_ID)
                    }
                try {
                    val image = timer.time(ArchiveReplayStage.REPLAY_JOIN) { awaitReplayImage(it, replayId, sessionId, from, deadline) }
                    timer.time(ArchiveReplayStage.REPLAY_POLL) { readPage(image) }
                } finally {
                    stopReplay(archive, replayId)
                }
            }
        } else {
            val image = followingImage(archive, reusable, from, through, transferThrough, deadline)
            timer.time(ArchiveReplayStage.REPLAY_POLL) { readPage(image) }
            check(image.position() <= through) { "persistent replay read exceeded the proven bound" }
            if (image.position() != collector.lastCompletedPosition) {
                checkNotNull(replayReuse).boundaryReopens.increment()
                closeActiveReplay()
            }
        }
        return last?.let { ArchiveFrameBoundary(collector.lastCompletedStartPosition, it, lastControlBytes) }
    }

    private fun followingImage(
        client: AeronArchive,
        identity: ReplayIdentity,
        from: Long,
        consumeThrough: Long,
        transferThrough: Long,
        deadline: Long,
    ): Image {
        val metrics = checkNotNull(replayReuse)
        val existing = activeReplay
        if (existing != null) {
            if (existing.identity == identity && existing.image.position() == from &&
                !existing.image.isClosed && !existing.image.isEndOfStream && transferThrough >= existing.transferThrough
            ) {
                check(!existing.limit.isClosed)
                existing.limit.setRelease(transferThrough)
                existing.consumeThrough = consumeThrough
                existing.transferThrough = transferThrough
                metrics.reusedPages.increment()
                return existing.image
            }
            closeActiveReplay()
        }

        val aeron = client.context().aeron()
        timer.time(ArchiveReplayStage.REPLAY_SPACE) { waitForReplaySpace(aeron, deadline) }
        val (sessionId, replayChannel) = replayDestination(aeron)
        val subscription =
            timer.time(
                ArchiveReplayStage.REPLAY_SUBSCRIBE,
            ) { aeron.addSubscription(replayChannel, SPLIT_QUERY_REPLAY_STREAM_ID) }
        var replayId: Long? = null
        var replayCounter: Counter? = null
        try {
            val limit = aeron.addCounter(SPLIT_BENCHMARK_REPLAY_LIMIT_TYPE, "comparison replay limit")
            replayCounter = limit
            limit.setRelease(transferThrough)
            val id =
                timer.time(ArchiveReplayStage.REPLAY_START) {
                    client.startBoundedReplay(
                        identity.recordingId,
                        from,
                        AeronArchive.REPLAY_ALL_AND_FOLLOW,
                        limit.id(),
                        replayChannel,
                        SPLIT_QUERY_REPLAY_STREAM_ID,
                    )
                }
            replayId = id
            val image = timer.time(ArchiveReplayStage.REPLAY_JOIN) { awaitReplayImage(subscription, id, sessionId, from, deadline) }
            activeReplay = ActiveReplay(client, identity, subscription, limit, id, image, consumeThrough, transferThrough)
            metrics.replayStarts.increment()
            return image
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            try {
                replayCounter.use {
                    subscription.use {
                        if (!Thread.currentThread().isInterrupted) replayId?.let { stopReplay(client, it) }
                    }
                }
            } catch (cleanup: Exception) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    private fun replayDestination(aeron: Aeron): Pair<Int, String> {
        val correlation = aeron.nextCorrelationId()
        val sessionId = correlation.toInt()
        return sessionId to "aeron:ipc?session-id=$sessionId|alias=$SPLIT_QUERY_REPLAY_ALIAS_PREFIX$correlation"
    }

    private fun waitForReplaySpace(
        aeron: Aeron,
        deadline: Long,
    ) {
        val driverFiles = Files.getFileStore(Path.of(aeron.context().aeronDirectoryName()))
        while (driverFiles.usableSpace < 2 * replayLogBytes) {
            check(System.nanoTime() - deadline < 0L) { "Archive 재생 IPC 로그 공간이 부족합니다" }
            Thread.sleep(20)
        }
    }

    private fun awaitReplayImage(
        subscription: Subscription,
        replayId: Long,
        sessionId: Int,
        from: Long,
        deadline: Long,
    ): Image {
        check(replayId.toInt() == sessionId) { "Archive 재생 세션이 요청과 다릅니다" }
        var image = subscription.imageBySessionId(sessionId)
        while (image == null) {
            waitForReplay(deadline)
            image = subscription.imageBySessionId(sessionId)
        }
        require(image.joinPosition() == from) { "재생 시작 위치가 요청과 다릅니다" }
        return image
    }

    private fun stopReplay(
        client: AeronArchive,
        replayId: Long,
    ) {
        try {
            timer.time(ArchiveReplayStage.REPLAY_STOP) { client.stopReplay(replayId) }
        } catch (failure: ArchiveException) {
            if (failure.errorCode() != ArchiveException.UNKNOWN_REPLAY) throw failure
        }
    }

    fun closeActiveReplay(stopServer: Boolean = true) {
        val opened = activeReplay ?: return
        activeReplay = null

        opened.limit.use {
            opened.subscription.use {
                if (stopServer) stopReplay(opened.client, opened.id)
            }
        }
    }

    private fun waitForReplay(deadline: Long) {
        check(System.nanoTime() - deadline < 0L) { "Archive 재생 시간이 초과했습니다" }
        Thread.sleep(1)
    }

    private companion object {
        const val SPLIT_BENCHMARK_REPLAY_LIMIT_TYPE = 4_061
        val replayLogBytes =
            LogBufferDescriptor.computeLogLength(TradingAeronRuntime.TERM_LENGTH_BYTES, Configuration.filePageSize())
    }
}
