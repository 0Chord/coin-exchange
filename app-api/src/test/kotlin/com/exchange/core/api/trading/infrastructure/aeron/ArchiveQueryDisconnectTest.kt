package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.bootstrap.isSplitNodeFatalError
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_QUERY_REPLAY_ALIAS_PREFIX
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_QUERY_REPLAY_STREAM_ID
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_QUERY_RESPONSE_ALIAS
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_QUERY_RESPONSE_STREAM_ID
import com.exchange.core.api.trading.infrastructure.aeron.recording.splitQueryArchiveContext
import io.aeron.ExclusivePublication
import io.aeron.archive.Archive
import io.aeron.archive.ArchiveThreadingMode
import io.aeron.archive.client.AeronArchive
import io.aeron.archive.client.ArchiveEvent
import io.aeron.archive.client.ArchiveException
import io.aeron.archive.status.RecordingPos
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import io.aeron.exceptions.AeronException
import org.agrona.concurrent.UnsafeBuffer
import org.agrona.concurrent.status.CountersReader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ArchiveQueryDisconnectTest {
    @Test
    @Timeout(30)
    fun `종료된 조회 세션에 재생 실패를 알리는 두 오류 모두 거래 노드를 중단하지 않는다`(
        @TempDir root: Path,
    ) {
        val directory = root.resolve("driver").toString()
        val driver =
            MediaDriver
                .Context()
                .aeronDirectoryName(directory)
                .dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED)
        val errors = LinkedBlockingQueue<Throwable>()
        val archive =
            Archive
                .Context()
                .aeronDirectoryName(directory)
                .archiveDir(root.resolve("archive").toFile())
                .controlChannelEnabled(false)
                .localControlChannel("aeron:ipc")
                .archiveClientContext(AeronArchive.Context().controlRequestChannel("aeron:ipc").controlResponseChannel("aeron:ipc"))
                .replicationChannel("aeron:udp?endpoint=127.0.0.1:0")
                .threadingMode(ArchiveThreadingMode.DEDICATED)
                .errorHandler { if (it !is AeronException || it.category() != AeronException.Category.WARN) errors.add(it) }

        MediaDriver.launch(driver).use {
            Archive.launch(archive).use {
                startReplayWithoutSubscriber(directory)
                val replay = assertIs<ArchiveException>(errors.poll(10, TimeUnit.SECONDS))
                assertFalse(isSplitNodeFatalError(replay), replay.message)
                val response = assertIs<ArchiveEvent>(errors.poll(5, TimeUnit.SECONDS))
                assertTrue(response.message.orEmpty().contains("response publication is closed"), response.message)
                assertFalse(isSplitNodeFatalError(response), response.message)
            }
        }
    }

    @Test
    fun `클러스터 응답이나 다른 Archive 오류에는 조회 세션 예외를 적용하지 않는다`() {
        val closed =
            "response publication is closed: ControlSession{controlSessionId=1, state=DONE, " +
                "controlPublication=Publication{registrationId=2, isClosed=true, streamId=$SPLIT_QUERY_RESPONSE_STREAM_ID, " +
                "channel='aeron:ipc?session-id=3|alias=$SPLIT_QUERY_RESPONSE_ALIAS|sparse=true', position=-4}}"

        fun fatal(message: String) = isSplitNodeFatalError(ArchiveEvent(message, AeronException.Category.ERROR))

        assertFalse(fatal(closed))
        assertTrue(fatal(closed.replace("streamId=$SPLIT_QUERY_RESPONSE_STREAM_ID", "streamId=20")))
        assertTrue(fatal(closed.replace(SPLIT_QUERY_RESPONSE_ALIAS, "$SPLIT_QUERY_RESPONSE_ALIAS-other")))
        assertTrue(fatal(closed.replace("aeron:ipc", "aeron:udp")))
        assertTrue(fatal(closed.replace("state=DONE", "state=ACTIVE")))
        assertTrue(fatal(closed.replace("isClosed=true", "isClosed=false")))
        assertTrue(fatal(closed.replace("is closed", "is at max position")))
        assertTrue(isSplitNodeFatalError(ArchiveException(closed, ArchiveException.GENERIC)))
    }

    private fun startReplayWithoutSubscriber(directory: String) {
        val writer =
            AeronArchive
                .Context()
                .aeronDirectoryName(directory)
                .controlRequestChannel("aeron:ipc")
                .controlResponseChannel("aeron:ipc")
        AeronArchive.connect(writer).use { client ->
            client.addRecordedExclusivePublication("aeron:ipc", 101).use { publication ->
                val recording = recordOneMessage(client, publication)
                val channel = "aeron:ipc?session-id=222|alias=${SPLIT_QUERY_REPLAY_ALIAS_PREFIX}222"
                AeronArchive.connect(splitQueryArchiveContext().aeronDirectoryName(directory)).use { reader ->
                    reader.startReplay(recording, 0, publication.position(), channel, SPLIT_QUERY_REPLAY_STREAM_ID)
                }
            }
        }
    }

    private fun recordOneMessage(
        client: AeronArchive,
        publication: ExclusivePublication,
    ): Long {
        val payload = UnsafeBuffer(byteArrayOf(1))
        while (publication.offer(payload) < 0) Thread.sleep(1)
        val counters = client.context().aeron().countersReader()
        var counter: Int
        do {
            Thread.sleep(1)
            counter = RecordingPos.findCounterIdBySession(counters, publication.sessionId(), client.archiveId())
        } while (counter == CountersReader.NULL_COUNTER_ID || counters.getCounterValue(counter) < publication.position())
        return RecordingPos.getRecordingId(counters, counter)
    }
}
