package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationFrame
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaLedgerFrameEncoder
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.settlement.ProvedSingleFillLedger
import io.aeron.logbuffer.FrameDescriptor
import org.agrona.DirectBuffer
import org.agrona.concurrent.OneToOneConcurrentArrayQueue
import org.agrona.concurrent.UnsafeBuffer
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32C

/** The caller supplies the proof namespace for one fresh probe generation. */
internal data class FollowerRingIdentity(
    val nonce: UUID,
    val lineageHigh: Long,
    val lineageLow: Long,
    val scopeSha256: String,
    val memberId: Int,
    val leaderId: Int,
    val term: Long,
) {
    init {
        require(nonce != UUID(0, 0) && memberId >= 0 && leaderId >= 0 && memberId != leaderId && term >= 0)
        require(scopeSha256.length == SHA_BYTES * 2)
        HexFormat.of().parseHex(scopeSha256)
    }

    internal fun encoded(): ByteArray =
        ByteBuffer
            .allocate(5 * Long.SIZE_BYTES + 2 * Int.SIZE_BYTES + SHA_BYTES)
            .putLong(nonce.mostSignificantBits)
            .putLong(nonce.leastSignificantBits)
            .putLong(lineageHigh)
            .putLong(lineageLow)
            .putLong(term)
            .putInt(memberId)
            .putInt(leaderId)
            .put(HexFormat.of().parseHex(scopeSha256))
            .array()
}

internal class FollowerLedgerBatchDraft private constructor(
    private val transactions: List<LedgerTransaction>?,
    private val provedFill: ProvedSingleFillLedger?,
) {
    constructor(transactions: List<LedgerTransaction>) : this(transactions, null)
    constructor(provedFill: ProvedSingleFillLedger) : this(null, provedFill)

    val size: Int get() = transactions?.size ?: 1

    fun materialize(): List<LedgerTransaction> = transactions ?: listOf(checkNotNull(provedFill).materialize())
}

internal data class FollowerLedgerDraft(
    val ordinal: Long,
    val previousPosition: Long,
    val frame: RecordedApplicationFrame,
    val batches: List<FollowerLedgerBatchDraft>,
)

/** One service producer and one side-worker consumer. The callback hands over detached frame bytes. */
internal class AppliedFollowerLedgerQueue(
    private val term: Long,
    capacity: Int = 256,
    private val onOverflow: ((ordinal: Long, capacity: Int, remainingDepth: Int) -> Unit)? = null,
) {
    private val queue =
        OneToOneConcurrentArrayQueue<FollowerLedgerDraft>(capacity.also { require(it in 2..1_024 && Integer.bitCount(it) == 1) })
    private val failure = AtomicReference<String?>()
    private var lastPosition = 0L
    private var ordinal = 0L

    @Volatile var sealed = false
        private set

    val invalidated: String? get() = failure.get()
    val capacity: Int get() = queue.capacity()

    // Only sample from the producer: its tail cannot change while the writer advances the head.
    fun depthOnProducer(): Int = (queue.addedCount() - queue.removedCount()).toInt()

    fun offer(
        frame: RecordedApplicationFrame,
        batches: List<List<LedgerTransaction>>,
    ): Boolean = offerDrafts(frame, batches.map(::FollowerLedgerBatchDraft))

    /** Fact batches and the frame payload must stay immutable after a successful offer. */
    fun offerDrafts(
        frame: RecordedApplicationFrame,
        batches: List<FollowerLedgerBatchDraft>,
    ): Boolean {
        if (invalidated != null) return false
        if (sealed || frame.position <= lastPosition || !alignedPosition(frame.position) ||
            frame.leadershipTermId != term || frame.clusterSessionId < 0 || frame.timestamp < 0 ||
            frame.bytes.size !in 1..MAX_INPUT_BYTES ||
            batches.size > MAX_BATCHES || batches.any { it.size !in 1..MAX_TRANSACTIONS } ||
            batches.sumOf { it.size } > MAX_TRANSACTIONS || ordinal == Long.MAX_VALUE
        ) {
            invalidate("invalid or oversized applied frame")
            return false
        }

        val nextOrdinal = ordinal + 1
        if (!queue.offer(FollowerLedgerDraft(nextOrdinal, lastPosition, frame, batches))) {
            // This full offer leaves the producer tail unchanged; the consumer can already have advanced its head.
            onOverflow?.invoke(nextOrdinal, queue.capacity(), (queue.addedCount() - queue.removedCount()).toInt())
            invalidate("applied-frame queue overflow")
            return false
        }
        ordinal = nextOrdinal
        lastPosition = frame.position
        return true
    }

    /** Quiesce the producer before sealing. The side worker may then drain pending entries. */
    fun seal() {
        sealed = true
    }

    fun invalidate(reason: String) {
        failure.compareAndSet(null, reason)
    }

    internal fun poll(): FollowerLedgerDraft? = queue.poll()

    internal fun requireTerm(expected: Long) = require(term == expected)
}

/** Each record is one complete application frame. An empty batch list is a real record. */
internal data class FollowerLedgerRecord(
    val ordinal: Long,
    val previousPosition: Long,
    val position: Long,
    val term: Long,
    val sessionId: Long,
    val timestamp: Long,
    val payloadLength: Int,
    val payloadSha256: ByteArray,
    val firstSequence: Long,
    val lastSequence: Long,
    val canonicalBytes: Long,
    val grouped: Boolean,
    val encodedValue: ByteArray?,
) {
    fun matchesArchiveFrame(
        frame: RecordedApplicationFrame,
        digest: MessageDigest,
    ): Boolean =
        position == frame.position && term == frame.leadershipTermId &&
            sessionId == frame.clusterSessionId && timestamp == frame.timestamp &&
            payloadLength == frame.bytes.size && payloadSha256.contentEquals(digest.digest(frame.bytes))
}

internal object FollowerLedgerRing {
    fun create(
        path: Path,
        identity: FollowerRingIdentity,
        queue: AppliedFollowerLedgerQueue,
        frameEncoder: KafkaLedgerFrameEncoder = BenchmarkLedgerFrameCodec,
    ): Writer {
        queue.requireTerm(identity.term)
        val memory =
            FileChannel.open(path, READ, WRITE, CREATE_NEW, NOFOLLOW_LINKS).use { channel ->
                channel.position(FILE_BYTES.toLong() - 1)
                check(channel.write(ByteBuffer.wrap(byteArrayOf(0))) == 1)
                channel.map(FileChannel.MapMode.READ_WRITE, 0L, FILE_BYTES.toLong())
            }
        val header = UnsafeBuffer(memory)
        val ring = OneToOneRingBuffer(UnsafeBuffer(memory, RING_OFFSET, RING_BYTES))
        writeIdentity(header, identity)
        header.putIntRelease(STATE, LIVE)
        return Writer(header, ring, queue, ClusterLineage(identity.lineageHigh, identity.lineageLow), frameEncoder)
    }

    fun open(
        path: Path,
        expected: FollowerRingIdentity,
    ): Reader {
        val memory =
            FileChannel.open(path, READ, WRITE, NOFOLLOW_LINKS).use { channel ->
                check(channel.size() == FILE_BYTES.toLong()) { "wrong probe file size" }
                channel.map(FileChannel.MapMode.READ_WRITE, 0L, FILE_BYTES.toLong())
            }
        val header = UnsafeBuffer(memory)
        requireUsable(header)
        verifyIdentity(header, expected)
        check(header.compareAndSetInt(READER_CLAIM, 0, 1)) { "probe already has a consumer" }
        requireUsable(header)
        return Reader(header, OneToOneRingBuffer(UnsafeBuffer(memory, RING_OFFSET, RING_BYTES)), expected.term)
    }

    private fun writeIdentity(
        header: UnsafeBuffer,
        identity: FollowerRingIdentity,
    ) {
        header.putInt(MAGIC_OFFSET, MAGIC)
        header.putInt(VERSION_OFFSET, VERSION)
        header.putBytes(IDENTITY_OFFSET, identity.encoded())
    }

    private fun verifyIdentity(
        header: UnsafeBuffer,
        expected: FollowerRingIdentity,
    ) {
        val identity = expected.encoded()
        val actual = ByteArray(identity.size)
        header.getBytes(IDENTITY_OFFSET, actual)
        check(
            header.getInt(MAGIC_OFFSET) == MAGIC && header.getInt(VERSION_OFFSET) == VERSION &&
                actual.contentEquals(identity),
        ) { "probe generation or source namespace differs" }
    }

    private fun requireUsable(header: UnsafeBuffer) {
        val state = header.getIntVolatile(STATE)
        check(state == LIVE || state == SEALED) { "probe generation unavailable" }
    }

    /** Only the side worker owns this writer and its mapped state. */
    internal class Writer internal constructor(
        private val header: UnsafeBuffer,
        private val ring: OneToOneRingBuffer,
        private val queue: AppliedFollowerLedgerQueue,
        private val lineage: ClusterLineage,
        private val frameEncoder: KafkaLedgerFrameEncoder,
    ) : AutoCloseable {
        private val bytes = ByteBuffer.allocate(MAX_RECORD_BYTES)
        private val source = UnsafeBuffer(bytes.array())
        private val digest = MessageDigest.getInstance("SHA-256")
        private val crc = CRC32C()
        private val sourceKey = "${lineage.high}:${lineage.low}"
        private var sequence = 0L

        fun isSealed(): Boolean = !syncLoss() && header.getIntVolatile(STATE) == SEALED

        /** Return after one record or immediately when idle or invalidated. */
        fun pump(): Boolean {
            if (syncLoss()) return false
            if (header.getIntVolatile(STATE) != LIVE) return false
            val draft = queue.poll()
            if (draft == null) {
                if (queue.sealed) {
                    // Poll after acquiring the seal so the producer cannot append after this empty check.
                    val finalDraft = queue.poll()
                    if (finalDraft != null) return write(finalDraft)
                    if (!syncLoss()) header.putIntRelease(STATE, SEALED)
                }
                return false
            }
            return write(draft)
        }

        private fun write(draft: FollowerLedgerDraft): Boolean {
            if (syncLoss()) return false
            try {
                val lastSequence = Math.addExact(sequence, draft.batches.size.toLong())
                val firstSequence = if (draft.batches.isEmpty()) sequence else sequence + 1
                val batches =
                    draft.batches.mapIndexed { index, batch ->
                        FundsLedgerBatch(lineage, firstSequence + index, draft.frame.position, batch.materialize())
                    }
                val canonicalBytes = batches.sumOf { it.canonicalBytes }
                val format =
                    when (batches.size) {
                        0 -> EMPTY
                        1 -> SINGLE
                        else -> GROUPED
                    }
                val maxEncodedBytes = if (format == GROUPED) canonicalBytes + Int.SIZE_BYTES else canonicalBytes
                check(maxEncodedBytes <= MAX_VALUE_BYTES) { "canonical frame exceeds the transport record bound" }
                val value =
                    when (format) {
                        EMPTY -> null
                        SINGLE -> FundsLedgerBatchCodec.encode(batches.single())
                        else -> encodeGrouped(batches)
                    }
                check(value == null || value.size.toLong() in 1..maxEncodedBytes)

                bytes.clear()
                bytes.putLong(draft.ordinal)
                bytes.putLong(draft.previousPosition)
                bytes.putLong(draft.frame.position)
                bytes.putLong(draft.frame.leadershipTermId)
                bytes.putLong(draft.frame.clusterSessionId)
                bytes.putLong(draft.frame.timestamp)
                bytes.putInt(draft.frame.bytes.size)
                bytes.put(digest.digest(draft.frame.bytes))
                bytes.putLong(firstSequence)
                bytes.putLong(lastSequence)
                bytes.putLong(canonicalBytes)
                bytes.put(format.toByte())
                bytes.putInt(value?.size ?: 0)
                if (value != null) bytes.put(value)
                crc.reset()
                crc.update(bytes.array(), 0, bytes.position())
                bytes.putInt(crc.value.toInt())
                if (syncLoss()) return false
                if (!ring.write(APPLIED_FRAME, source, 0, bytes.position())) {
                    queue.invalidate("shared frame ring overflow")
                }
                if (syncLoss()) return false
                sequence = lastSequence
                return true
            } catch (failure: RuntimeException) {
                queue.invalidate("could not encode one complete Kafka value: ${failure.message}")
                syncLoss()
                return false
            }
        }

        private fun encodeGrouped(batches: List<FundsLedgerBatch>): ByteArray {
            val topic = BenchmarkLedgerFrameCodec.LEDGER_TOPIC
            val grouped =
                checkNotNull(frameEncoder.encode(LedgerPublicationFrame(batches), topic, sourceKey)) {
                    "grouped format would require multiple Kafka records"
                }
            check(grouped.topic() == topic && grouped.partition() == 0 && grouped.key() == sourceKey)
            val header = grouped.headers().toArray().single()
            check(header.key() == BenchmarkLedgerFrameCodec.FORMAT_HEADER && header.value().contentEquals(byteArrayOf(1)))
            check(BenchmarkLedgerFrameCodec.entryCount(grouped.headers(), grouped.value(), allowFrames = true) == batches.size)
            return grouped.value()
        }

        private fun syncLoss(): Boolean {
            if (queue.invalidated == null) return false
            header.putIntRelease(STATE, INVALID)
            return true
        }

        override fun close() {
            if (!syncLoss() && header.getIntVolatile(STATE) != SEALED) {
                queue.invalidate("probe writer stopped without a seal")
                syncLoss()
            }
        }
    }

    /** Only one reader may advance the Agrona consumer position. */
    internal class Reader internal constructor(
        private val header: UnsafeBuffer,
        private val ring: OneToOneRingBuffer,
        private val term: Long,
    ) {
        private var ordinal = 0L
        private var lastPosition = 0L
        private var lastSequence = 0L
        private var failed = false
        private val crc = CRC32C()

        /** Recheck the probe generation when the caller uses a previously polled packet. */
        fun checkUsable() {
            check(!failed)
            requireUsable(header)
        }

        /** Null means no record was available, including when draining a sealed source. */
        fun poll(): FollowerLedgerRecord? {
            check(!failed)
            return try {
                requireUsable(header)
                var decoded: FollowerLedgerRecord? = null
                ring.read({ type, buffer, index, length ->
                    check(type == APPLIED_FRAME && length in MIN_RECORD_BYTES..MAX_RECORD_BYTES)
                    decoded = decode(buffer, index, length)
                }, 1)
                requireUsable(header)
                decoded?.also {
                    check(
                        ordinal < Long.MAX_VALUE && it.ordinal == ordinal + 1 && it.previousPosition == lastPosition &&
                            it.position > lastPosition && alignedPosition(it.position) && it.term == term,
                    ) { "probe frame sequence, position or term changed" }
                    if (it.encodedValue == null) {
                        check(it.firstSequence == lastSequence && it.lastSequence == lastSequence)
                    } else {
                        check(lastSequence < Long.MAX_VALUE && it.firstSequence == lastSequence + 1)
                    }
                    ordinal = it.ordinal
                    lastPosition = it.position
                    lastSequence = it.lastSequence
                }
            } catch (failure: Exception) {
                failed = true
                throw failure
            }
        }

        fun isDrained(): Boolean {
            check(!failed)
            requireUsable(header)
            val drained = header.getIntVolatile(STATE) == SEALED && ring.size() == 0
            requireUsable(header)
            return drained
        }

        private fun decode(
            buffer: DirectBuffer,
            index: Int,
            length: Int,
        ): FollowerLedgerRecord {
            val offset = buffer.wrapAdjustment() + index
            val mapped = checkNotNull(buffer.byteBuffer()).duplicate()
            mapped.position(offset)
            mapped.limit(offset + length)
            val input = mapped.slice().order(ByteOrder.BIG_ENDIAN)
            crc.reset()
            crc.update(input.duplicate().limit(length - Int.SIZE_BYTES))
            check(crc.value.toInt() == input.getInt(length - Int.SIZE_BYTES)) { "probe packet checksum mismatch" }
            input.limit(length - Int.SIZE_BYTES)

            val ordinal = input.long
            val previous = input.long
            val position = input.long
            val term = input.long
            val sessionId = input.long
            val timestamp = input.long
            val payloadLength = input.int
            check(sessionId >= 0 && timestamp >= 0 && payloadLength in 1..MAX_INPUT_BYTES)
            val digest = ByteArray(SHA_BYTES).also { input.get(it) }
            val firstSequence = input.long
            val lastSequence = input.long
            val canonicalBytes = input.long
            val format = input.get().toInt()
            val valueBytes = input.int
            check(valueBytes >= 0 && valueBytes == input.remaining())
            check(canonicalBytes in 0..MAX_VALUE_BYTES.toLong())
            when (format) {
                EMPTY -> {
                    check(valueBytes == 0 && canonicalBytes == 0L && firstSequence == lastSequence)
                }

                SINGLE -> {
                    check(firstSequence > 0 && firstSequence == lastSequence && valueBytes.toLong() in 1..canonicalBytes)
                }

                GROUPED -> {
                    check(firstSequence > 0 && lastSequence > firstSequence)
                    val encodedBound = canonicalBytes + Int.SIZE_BYTES
                    check(encodedBound <= MAX_VALUE_BYTES && valueBytes.toLong() in Int.SIZE_BYTES + 1L..encodedBound)
                    val count = input.getInt(input.position())
                    check(count in 2..MAX_BATCHES && lastSequence - firstSequence + 1 == count.toLong())
                }

                else -> {
                    error("unknown probe packet format")
                }
            }
            val value = if (format == EMPTY) null else ByteArray(valueBytes).also { input.get(it) }
            return FollowerLedgerRecord(
                ordinal,
                previous,
                position,
                term,
                sessionId,
                timestamp,
                payloadLength,
                digest,
                firstSequence,
                lastSequence,
                canonicalBytes,
                format == GROUPED,
                value,
            )
        }
    }

    private const val MAGIC = 0x464C4447
    private const val VERSION = 2
    private const val MAGIC_OFFSET = 64
    private const val VERSION_OFFSET = 68
    private const val IDENTITY_OFFSET = 72
    private const val STATE = 0
    private const val LIVE = 1
    private const val SEALED = 2
    private const val INVALID = 3
    private const val APPLIED_FRAME = 1
    private const val EMPTY = 0
    private const val SINGLE = 1
    private const val GROUPED = 2
    private const val READER_CLAIM = 192
    private const val RING_OFFSET = 256
    private const val RING_CAPACITY = 32 * 1024 * 1024
    private val RING_BYTES = RING_CAPACITY + RingBufferDescriptor.TRAILER_LENGTH
    private val FILE_BYTES = RING_OFFSET + RING_BYTES
}

private fun alignedPosition(position: Long): Boolean = position % FrameDescriptor.FRAME_ALIGNMENT == 0L

private const val SHA_BYTES = 32
private const val MAX_INPUT_BYTES = 16_384
private const val MAX_BATCHES = 128
private const val MAX_TRANSACTIONS = 128
private const val MAX_RECORD_BYTES = 256 * 1024
private const val MIN_RECORD_BYTES = 9 * Long.SIZE_BYTES + SHA_BYTES + 3 * Int.SIZE_BYTES + 1
private const val MAX_VALUE_BYTES = MAX_RECORD_BYTES - MIN_RECORD_BYTES
