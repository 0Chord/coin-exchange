package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationFrame
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaLedgerFrameEncoder
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.topology.ClusterLineage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FollowerLedgerRingTest {
    @TempDir lateinit var directory: Path

    private val lineage = ClusterLineage(41, 42)
    private val identity = FollowerRingIdentity(UUID(1, 2), lineage.high, lineage.low, "a".repeat(64), 2, 1, 7)
    private val topic = BenchmarkLedgerFrameCodec.LEDGER_TOPIC
    private val sourceKey = "${lineage.high}:${lineage.low}"
    private val postings =
        listOf(
            LedgerPosting("USER:buyer:USDT:AVAILABLE", AssetId("USDT"), LedgerPostingSide.DEBIT, Amount(200)),
            LedgerPosting("USER:buyer:USDT:HOLD", AssetId("USDT"), LedgerPostingSide.CREDIT, Amount(200)),
        )

    @Test
    fun `singleton empty and grouped frames retain exact Kafka values and input identity`() {
        val path = directory.resolve("exact.ring")
        val queue = AppliedFollowerLedgerQueue(identity.term)
        val singleInput = input(64)
        val emptyInput = input(160)
        val groupedInput = input(384)
        val one = listOf(transaction("single"))
        val two = listOf(transaction("group-a"))
        val three = listOf(transaction("group-b"))
        val singleton = FundsLedgerBatch(lineage, 1L, singleInput.position, one)
        val grouped =
            LedgerPublicationFrame(
                listOf(
                    FundsLedgerBatch(lineage, 2L, groupedInput.position, two),
                    FundsLedgerBatch(lineage, 3L, groupedInput.position, three),
                ),
            )
        val reference = assertNotNull(BenchmarkLedgerFrameCodec.encode(grouped, topic, sourceKey))
        val digest = MessageDigest.getInstance("SHA-256")

        FollowerLedgerRing.create(path, identity, queue, BenchmarkLedgerFrameCodec.withCachedPostings()).use { writer ->
            val reader = FollowerLedgerRing.open(path, identity)
            assertNull(reader.poll())
            assertFalse(reader.isDrained())

            assertTrue(queue.offer(singleInput, listOf(one)))
            assertTrue(queue.offer(emptyInput, emptyList()))
            assertTrue(queue.offer(groupedInput, listOf(two, three)))
            queue.seal()
            repeat(3) { assertTrue(writer.pump()) }
            assertFalse(writer.pump())
            assertTrue(writer.isSealed())
            assertFalse(reader.isDrained())

            val single = assertNotNull(reader.poll())
            assertSource(singleInput, single, ordinal = 1L, previous = 0L, digest = digest)
            assertEquals(1L, single.firstSequence)
            assertEquals(1L, single.lastSequence)
            assertEquals(singleton.canonicalBytes, single.canonicalBytes)
            assertFalse(single.grouped)
            assertContentEquals(FundsLedgerBatchCodec.encode(singleton), assertNotNull(single.encodedValue))

            val empty = assertNotNull(reader.poll())
            assertSource(emptyInput, empty, ordinal = 2L, previous = singleInput.position, digest = digest)
            assertEquals(1L, empty.firstSequence)
            assertEquals(1L, empty.lastSequence)
            assertEquals(0L, empty.canonicalBytes)
            assertFalse(empty.grouped)
            assertNull(empty.encodedValue)

            val frame = assertNotNull(reader.poll())
            assertSource(groupedInput, frame, ordinal = 3L, previous = emptyInput.position, digest = digest)
            assertEquals(2L, frame.firstSequence)
            assertEquals(3L, frame.lastSequence)
            assertEquals(grouped.batches.sumOf { it.canonicalBytes }, frame.canonicalBytes)
            assertTrue(frame.grouped)
            assertContentEquals(reference.value(), assertNotNull(frame.encodedValue))
            assertContentEquals(byteArrayOf(1), reference.headers().lastHeader(BenchmarkLedgerFrameCodec.FORMAT_HEADER).value())
            assertNull(reader.poll())
            assertTrue(reader.isDrained())
        }
    }

    @Test
    fun `reader requires the exact generation and can be claimed only once`() {
        val path = directory.resolve("identity.ring")
        val queue = AppliedFollowerLedgerQueue(identity.term)
        FollowerLedgerRing.create(path, identity, queue).use {
            val otherIdentities =
                listOf(
                    identity.copy(nonce = UUID(9, 9)),
                    identity.copy(lineageLow = 43),
                    identity.copy(scopeSha256 = "b".repeat(64)),
                    identity.copy(memberId = 3),
                    identity.copy(leaderId = 0),
                    identity.copy(term = 8),
                )
            for (other in otherIdentities) {
                assertFailsWith<IllegalStateException> { FollowerLedgerRing.open(path, other) }
            }
            assertFailsWith<FileAlreadyExistsException> {
                FollowerLedgerRing.create(path, identity, queue)
            }
            val reader = FollowerLedgerRing.open(path, identity)
            assertNull(reader.poll())
            assertFailsWith<IllegalStateException> { FollowerLedgerRing.open(path, identity) }
        }
    }

    @Test
    fun `altering a ready value fails before delivery and poisons the reader`() {
        val path = directory.resolve("corrupt.ring")
        val queue = AppliedFollowerLedgerQueue(identity.term)
        val frame = input(64)
        val transactions = listOf(transaction("corruption-witness"))
        val value = FundsLedgerBatchCodec.encode(FundsLedgerBatch(lineage, 1L, frame.position, transactions))

        FollowerLedgerRing.create(path, identity, queue).use { writer ->
            val reader = FollowerLedgerRing.open(path, identity)
            assertTrue(queue.offer(frame, listOf(transactions)))
            assertTrue(writer.pump())
            flipLastMatchingByte(path, value)
            val failure = assertFailsWith<IllegalStateException> { reader.poll() }
            assertEquals("probe packet checksum mismatch", failure.message)
            assertFailsWith<IllegalStateException> { reader.poll() }
            assertFailsWith<IllegalStateException> { reader.checkUsable() }
        }
    }

    @Test
    fun `callback queue overflow invalidates previously buffered packets`() {
        val path = directory.resolve("queue-full.ring")
        val overflows = mutableListOf<Triple<Long, Int, Int>>()
        val queue =
            AppliedFollowerLedgerQueue(identity.term, capacity = 2) { ordinal, capacity, remainingDepth ->
                overflows.add(Triple(ordinal, capacity, remainingDepth))
            }
        FollowerLedgerRing.create(path, identity, queue).use { writer ->
            val reader = FollowerLedgerRing.open(path, identity)
            assertTrue(queue.offer(input(64), emptyList()))
            assertTrue(writer.pump())
            assertTrue(queue.offer(input(128), emptyList()))
            assertTrue(queue.offer(input(160), emptyList()))
            assertFalse(queue.offer(input(192), emptyList()))
            assertEquals("applied-frame queue overflow", queue.invalidated)
            assertFalse(writer.pump())
            assertFalse(queue.offer(input(224), emptyList()))
            assertEquals(listOf(Triple(4L, 2, 2)), overflows)
            assertFailsWith<IllegalStateException> { reader.poll() }
            assertFailsWith<IllegalStateException> { reader.checkUsable() }
        }
    }

    @Test
    fun `expanded callback queue retains an ordered 300 frame burst`() {
        val queue = AppliedFollowerLedgerQueue(identity.term, capacity = 512)
        for (index in 1..300) {
            val batches = if (index % 3 == 0) emptyList() else listOf(listOf(transaction("queued-$index")))
            assertTrue(queue.offer(input(index * 64L), batches))
        }
        assertEquals(512, queue.capacity)
        assertEquals(300, queue.depthOnProducer())
        for (index in 1..300) {
            val draft = checkNotNull(queue.poll())
            assertEquals(index.toLong(), draft.ordinal)
            assertEquals((index - 1) * 64L, draft.previousPosition)
            assertEquals(index * 64L, draft.frame.position)
            assertEquals(if (index % 3 == 0) 0 else 1, draft.batches.size)
        }
        assertEquals(0, queue.depthOnProducer())
        assertNull(queue.poll())
        assertNull(queue.invalidated)
    }

    @Test
    fun `each comparison capacity still invalidates on its first rejected offer`() {
        for (capacity in listOf(256, 512)) {
            val overflow = mutableListOf<Triple<Long, Int, Int>>()
            val queue =
                AppliedFollowerLedgerQueue(identity.term, capacity) { ordinal, limit, remaining ->
                    overflow.add(Triple(ordinal, limit, remaining))
                }
            for (index in 1..capacity) {
                assertTrue(queue.offer(input(index * 64L), emptyList()))
            }
            assertEquals(capacity, queue.depthOnProducer())
            assertFalse(queue.offer(input((capacity + 1) * 64L), emptyList()))
            assertEquals(listOf(Triple(capacity + 1L, capacity, capacity)), overflow)
            assertEquals("applied-frame queue overflow", queue.invalidated)
            assertFalse(queue.offer(input((capacity + 2) * 64L), emptyList()))
        }
    }

    @Test
    fun `shared ring overflow is sticky with any mapped capacity`() {
        val path = directory.resolve("ring-full.ring")
        val queue = AppliedFollowerLedgerQueue(identity.term)
        val transactions = List(96) { index -> transaction("large-$index-${"x".repeat(400)}") }
        val valueBytes =
            FundsLedgerBatchCodec.encode(FundsLedgerBatch(lineage, 1L, 64L, transactions)).size

        FollowerLedgerRing.create(path, identity, queue).use { writer ->
            val reader = FollowerLedgerRing.open(path, identity)
            // Every record takes at least valueBytes. Even the full mapped file cannot fit this many records.
            val bound = Files.size(path) / valueBytes + 1L
            var ordinal = 1L
            while (ordinal <= bound && queue.invalidated == null) {
                assertTrue(queue.offer(input(64L * ordinal), listOf(transactions)))
                if (!writer.pump()) break
                ordinal++
            }
            assertEquals("shared frame ring overflow", queue.invalidated)
            assertFalse(queue.offer(input(64L * (ordinal + 1)), emptyList()))
            assertFalse(writer.pump())
            assertFailsWith<IllegalStateException> { reader.poll() }
            assertFailsWith<IllegalStateException> { reader.checkUsable() }
        }
    }

    @Test
    fun `grouped frames cannot fall back to multiple Kafka values`() {
        val path = directory.resolve("unsupported-group.ring")
        val queue = AppliedFollowerLedgerQueue(identity.term)
        val unsupported = KafkaLedgerFrameEncoder { _, _, _ -> null }
        FollowerLedgerRing.create(path, identity, queue, unsupported).use { writer ->
            val reader = FollowerLedgerRing.open(path, identity)
            assertTrue(queue.offer(input(64), listOf(listOf(transaction("one")), listOf(transaction("two")))))
            assertFalse(writer.pump())
            assertTrue(assertNotNull(queue.invalidated).contains("grouped format would require multiple Kafka records"))
            assertFailsWith<IllegalStateException> { reader.poll() }
        }
    }

    private fun input(position: Long): RecordedApplicationFrame =
        RecordedApplicationFrame(
            bytes = "recorded-funds-input-$position".encodeToByteArray(),
            position = position,
            leadershipTermId = identity.term,
            clusterSessionId = 31L,
            timestamp = 1_700_000_000_000L + position,
        )

    private fun transaction(id: String): LedgerTransaction =
        LedgerTransaction("ledger-$id", "source-$id", LedgerTransactionType.SETTLEMENT, Instant.EPOCH, postings)

    private fun assertSource(
        input: RecordedApplicationFrame,
        observed: FollowerLedgerRecord,
        ordinal: Long,
        previous: Long,
        digest: MessageDigest,
    ) {
        assertEquals(ordinal, observed.ordinal)
        assertEquals(previous, observed.previousPosition)
        assertEquals(input.position, observed.position)
        assertEquals(input.leadershipTermId, observed.term)
        assertEquals(input.clusterSessionId, observed.sessionId)
        assertEquals(input.timestamp, observed.timestamp)
        assertEquals(input.bytes.size, observed.payloadLength)
        assertContentEquals(digest.digest(input.bytes), observed.payloadSha256)
        assertTrue(observed.matchesArchiveFrame(input, digest))
        val altered =
            listOf(
                input.copy(position = input.position + 32L),
                input.copy(leadershipTermId = input.leadershipTermId + 1L),
                input.copy(clusterSessionId = input.clusterSessionId + 1L),
                input.copy(timestamp = input.timestamp + 1L),
                input.copy(bytes = input.bytes.copyOf(input.bytes.size - 1)),
                input.copy(bytes = input.bytes.copyOf().also { it[0] = 0 }),
            )
        for (other in altered) assertFalse(observed.matchesArchiveFrame(other, digest))
    }

    private fun flipLastMatchingByte(
        path: Path,
        value: ByteArray,
    ) {
        // The packet is the only data written in this fixture. Locate its exact encoded payload without ring offsets.
        val prefix = ByteArray(value.size + 4_096)
        FileChannel.open(path, READ, WRITE).use { channel ->
            val buffer = ByteBuffer.wrap(prefix)
            while (buffer.hasRemaining()) check(channel.read(buffer) > 0)
            val start =
                (0..prefix.size - value.size).single { offset ->
                    value.indices.all { index -> prefix[offset + index] == value[index] }
                }
            val last = start + value.lastIndex
            val replacement = byteArrayOf((prefix[last].toInt() xor 1).toByte())
            assertEquals(1, channel.write(ByteBuffer.wrap(replacement), last.toLong()))
        }
    }
}
