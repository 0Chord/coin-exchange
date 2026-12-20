package com.exchange.core.api.trading.infrastructure.aeron.snapshot

import io.aeron.FragmentAssembler
import io.aeron.Image
import io.aeron.cluster.service.Cluster
import java.io.InputStream

internal class AeronSnapshotInput(
    private val image: Image,
    private val cluster: Cluster,
) : InputStream() {
    private val chunks = ArrayDeque<ByteArray>()
    private var current = ByteArray(0)
    private var offset = 0
    private val assembler =
        FragmentAssembler { buffer, start, length, _ ->
            check(length in 1..SNAPSHOT_CHUNK_BYTES) { "invalid snapshot chunk length" }
            chunks.addLast(ByteArray(length).also { buffer.getBytes(start, it) })
        }

    override fun read(): Int = if (availableChunk()) current[offset++].toInt() and 0xff else -1

    override fun read(
        target: ByteArray,
        start: Int,
        count: Int,
    ): Int {
        java.util.Objects.checkFromIndexSize(start, count, target.size)
        if (count == 0) return 0
        if (!availableChunk()) return -1
        val copied = minOf(count, current.size - offset)
        current.copyInto(target, start, offset, offset + copied)
        offset += copied
        return copied
    }

    private fun availableChunk(): Boolean {
        if (offset < current.size) return true
        val deadline = System.nanoTime() + SNAPSHOT_PROGRESS_TIMEOUT_NS
        while (chunks.isEmpty()) {
            val work = image.poll(assembler, 8)
            if (chunks.isNotEmpty()) break
            if (image.isEndOfStream) return false
            check(!image.isClosed) { "snapshot image closed before end of recording" }
            check(!Thread.currentThread().isInterrupted && System.nanoTime() - deadline < 0) {
                "snapshot image did not make progress"
            }
            cluster.idleStrategy().idle(work)
        }
        current = chunks.removeFirst()
        offset = 0
        return true
    }
}
