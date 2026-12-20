package com.exchange.core.api.trading.infrastructure.aeron.snapshot

import io.aeron.ExclusivePublication
import io.aeron.Publication
import io.aeron.cluster.service.Cluster
import org.agrona.concurrent.UnsafeBuffer
import java.io.OutputStream

/** Snapshot 바이트를 작은 Aeron 메시지로 나눠 스트리밍하며, recording 전체를 담는 버퍼는 보관하지 않는다. */
internal class AeronSnapshotOutput(
    private val publication: ExclusivePublication,
    private val cluster: Cluster,
) : OutputStream() {
    private val bytes = ByteArray(SNAPSHOT_CHUNK_BYTES)
    private val buffer = UnsafeBuffer(bytes)
    private var length = 0

    override fun write(value: Int) {
        bytes[length++] = value.toByte()
        if (length == bytes.size) flush()
    }

    override fun write(
        source: ByteArray,
        offset: Int,
        count: Int,
    ) {
        java.util.Objects.checkFromIndexSize(offset, count, source.size)
        var position = offset
        val end = offset + count
        while (position < end) {
            val copied = minOf(end - position, bytes.size - length)
            source.copyInto(bytes, length, position, position + copied)
            length += copied
            position += copied
            if (length == bytes.size) flush()
        }
    }

    override fun flush() {
        if (length == 0) return
        val deadline = System.nanoTime() + SNAPSHOT_PROGRESS_TIMEOUT_NS
        while (true) {
            val result = publication.offer(buffer, 0, length)
            if (result > 0) {
                length = 0
                return
            }
            check(result != Publication.CLOSED && result != Publication.MAX_POSITION_EXCEEDED) {
                "snapshot publication cannot progress: $result"
            }
            check(!Thread.currentThread().isInterrupted && System.nanoTime() - deadline < 0) {
                "snapshot publication did not make progress"
            }
            cluster.idleStrategy().idle()
        }
    }
}
