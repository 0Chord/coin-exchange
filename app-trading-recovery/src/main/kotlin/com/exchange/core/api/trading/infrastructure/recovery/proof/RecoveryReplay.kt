package com.exchange.core.api.trading.infrastructure.recovery.proof

import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedReplayCollector
import io.aeron.FragmentAssembler
import io.aeron.Subscription
import io.aeron.archive.client.AeronArchive
import io.aeron.logbuffer.FragmentHandler
import java.util.concurrent.TimeUnit

/** 유한 범위의 Archive replay는 메시지 경계를 보존하며, 애플리케이션 명령을 전달하지 않는다. */
internal class RecoveryReplay(
    private val archive: AeronArchive,
    recordingId: Long,
    start: Long,
    length: Long,
    private val streamId: Int,
) : AutoCloseable {
    private val replayId = archive.startReplay(recordingId, start, length, "aeron:ipc", streamId)
    private val subscription: Subscription = archive.context().aeron().addSubscription("aeron:ipc?session-id=${replayId.toInt()}", streamId)
    private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
    private var image: io.aeron.Image? = null
    var completedThrough: Long = start
        private set
    private val queue = ArrayDeque<Pair<ByteArray, Long>>()
    private val assembler =
        FragmentAssembler { buffer, offset, size, header ->
            require(size in 1..65_536) { "recovery message exceeds bound" }
            queue.addLast(ByteArray(size).also { buffer.getBytes(offset, it) } to header.position())
        }

    fun next(): Pair<ByteArray, Long>? {
        while (queue.isEmpty()) {
            if (poll(assembler) && queue.isEmpty()) return null
        }
        return queue.removeFirst().also { completedThrough = it.second }
    }

    fun collect(collector: RecordedReplayCollector) {
        val handler = FragmentHandler(collector::onFragment)
        while (!poll(handler)) {
            check(collector.failure == null) { checkNotNull(collector.failure) }
        }
        check(collector.failure == null) { checkNotNull(collector.failure) }
    }

    /** true는 유한 replay가 완전히 끝났다는 뜻이다. */
    private fun poll(handler: FragmentHandler): Boolean {
        if (image == null) image = subscription.imageBySessionId(replayId.toInt())
        val current = image
        if (current != null) {
            current.poll(handler, 8)
            if (current.isEndOfStream) return true
            check(!current.isClosed) { "recovery replay closed before its bound" }
        }
        archive.checkForErrorResponse()
        check(System.nanoTime() - deadline < 0) { "recovery replay timed out" }
        Thread.onSpinWait()
        return false
    }

    override fun close() {
        subscription.close()
        try {
            archive.stopReplay(replayId)
        } catch (
            _: io.aeron.archive.client.ArchiveException,
        ) {
        }
    }
}
