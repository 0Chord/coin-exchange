package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationPosition
import com.exchange.core.api.ledger.stream.application.model.PreencodedLedgerPublicationFrame
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaFundsLedgerPublicationWorker
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaLedgerProducerFactory
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaLedgerPublicationProducerFactory
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaPreencodedLedgerRecord
import com.exchange.core.api.trading.infrastructure.aeron.archive.AeronSplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.archive.ArchiveReplayReuseMetrics
import com.exchange.core.api.trading.infrastructure.aeron.archive.ArchiveReplayStage
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveMember
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.ArchiveFundsLedgerPublication
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.ArchiveLedgerPublicationSource
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.PreencodedArchiveLedger
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.common.AssetId
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerGroupMetadata
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.config.TopicConfig
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.StringDeserializer
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.LongAdder
import java.util.concurrent.locks.LockSupport

private const val BENCHMARK_LEDGER_TOPIC = "benchmark-funds-ledger"
private const val BENCHMARK_POSITION_TOPIC = "benchmark-funds-position"
private val benchmarkKafkaJson = jacksonObjectMapper()

private class LedgerBenchmarkTopics(
    val grouped: Boolean,
) {
    val ledger = if (grouped) BenchmarkLedgerFrameCodec.LEDGER_TOPIC else BENCHMARK_LEDGER_TOPIC
    val position = if (grouped) BenchmarkLedgerFrameCodec.POSITION_TOPIC else BENCHMARK_POSITION_TOPIC
}

/** Publishes the selected live leader's Archive through the existing WAS worker, without starting Spring or PostgreSQL. */
fun main() {
    val environment = System.getenv()
    val bootstrapServers = environment.getValue("KAFKA_BENCH_BOOTSTRAP_SERVERS")
    val control = Path.of(environment["FUNDING_CONTROL_DIRECTORY"] ?: "/control")
    val topics = LedgerBenchmarkTopics(environment["KAFKA_BENCH_GROUPED_LEDGER_VALUES"]?.toBooleanStrict() ?: false)
    val settings = SplitClusterSettings(environment).node()
    require(settings.role == TradingServiceRole.FUNDS)
    val transport = settings.transport
    val lineage = settings.configuration.fundsLineage
    val source = SplitArchiveMember(transport.memberId, transport.driverDirectory, transport.clusterDirectory)
    val started = AtomicBoolean()
    val commits = ConcurrentLinkedQueue<LedgerPageCommit>()
    val archiveStageTiming = environment["KAFKA_BENCH_ARCHIVE_STAGE_TIMING"]?.toBooleanStrict() ?: false
    val replayMetrics = LedgerReplayMetrics(if (archiveStageTiming) ArchiveReplayStageMetrics() else null)
    writeBoundedHttpArtifact(
        control.resolve("kafka-archive-stage-timing"),
        archiveStageTiming.toString().toByteArray(),
        replaceExisting = false,
    )
    val reuseArchiveReplay = environment["KAFKA_BENCH_REUSE_ARCHIVE_REPLAY"]?.toBooleanStrict() ?: false
    val reuseRecordingLog = environment["KAFKA_BENCH_REUSE_RECORDING_LOG"]?.toBooleanStrict() ?: false
    require(!reuseRecordingLog || reuseArchiveReplay)
    val replayReuse = if (reuseArchiveReplay) ArchiveReplayReuseMetrics(reuseRecordingLog) else null
    writeBoundedHttpArtifact(
        control.resolve("kafka-reuse-recording-log"),
        reuseRecordingLog.toString().toByteArray(),
        replaceExisting = false,
    )
    writeBoundedHttpArtifact(
        control.resolve("kafka-reuse-archive-replay"),
        reuseArchiveReplay.toString().toByteArray(),
        replaceExisting = false,
    )
    val ledgerOnlyReplay = environment["KAFKA_BENCH_LEDGER_ONLY_REPLAY"]?.toBooleanStrict() ?: false
    val replayMode = if (ledgerOnlyReplay) "ledger-only" else "full"
    val defaultTransactionSequences = ArchiveFundsLedgerPublication.DEFAULT_TRANSACTION_SEQUENCES
    val maxTransactionSequences = environment["KAFKA_BENCH_MAX_TRANSACTION_SEQUENCES"]?.toInt() ?: defaultTransactionSequences
    require(maxTransactionSequences == defaultTransactionSequences || (maxTransactionSequences == 8_192 && topics.grouped))
    writeBoundedHttpArtifact(
        control.resolve("kafka-max-transaction-sequences"),
        maxTransactionSequences.toString().toByteArray(),
        replaceExisting = false,
    )
    writeBoundedHttpArtifact(control.resolve("kafka-replay-mode"), replayMode.toByteArray(), replaceExisting = false)

    val replayPageKiB = environment["KAFKA_BENCH_REPLAY_PAGE_KIB"]?.toInt() ?: 4096
    require(replayPageKiB in setOf(256, 512, 4096) && (replayPageKiB == 4096 || topics.grouped))
    writeBoundedHttpArtifact(control.resolve("kafka-replay-page-kib"), replayPageKiB.toString().toByteArray(), replaceExisting = false)

    val cachePostings = environment["KAFKA_BENCH_CACHE_POSTINGS"]?.toBooleanStrict() ?: false
    val cachePostingLengths = System.getProperty("exchange.benchmark.ledger-cache-posting-lengths")?.toBooleanStrict() ?: false
    validatePostingCaches(topics.grouped, cachePostings, cachePostingLengths)
    writeBoundedHttpArtifact(control.resolve("kafka-cache-postings"), cachePostings.toString().toByteArray(), replaceExisting = false)
    writeBoundedHttpArtifact(
        control.resolve("kafka-cache-posting-lengths"),
        cachePostingLengths.toString().toByteArray(),
        replaceExisting = false,
    )
    val encoder =
        when {
            !topics.grouped -> null
            cachePostings -> BenchmarkLedgerFrameCodec.withCachedPostings()
            else -> BenchmarkLedgerFrameCodec
        }

    val coalesceFollowerArchive = environment["KAFKA_BENCH_FOLLOWER_ARCHIVE_COALESCE"]?.toBooleanStrict() ?: false
    val prefetchAtFiniteHead = environment["KAFKA_BENCH_PREFETCH_AT_FINITE_HEAD"]?.toBooleanStrict() ?: false
    val replayLookahead = environment["KAFKA_BENCH_REPLAY_LOOKAHEAD"]?.toBooleanStrict() ?: false
    val followerRing =
        environment["KAFKA_BENCH_FOLLOWER_LEDGER_RING_NONCE"]?.let { rawNonce ->
            require(topics.grouped && ledgerOnlyReplay)
            BenchmarkFollowerLedgerRing(control, UUID.fromString(rawNonce), settings, coalesceFollowerArchive, prefetchAtFiniteHead)
        }
    require(!coalesceFollowerArchive || followerRing != null)
    require(!prefetchAtFiniteHead || followerRing != null)
    require(!reuseArchiveReplay || (topics.grouped && ledgerOnlyReplay))
    require(!replayLookahead || (reuseArchiveReplay && prefetchAtFiniteHead))
    writeBoundedHttpArtifact(
        control.resolve("kafka-replay-lookahead"),
        replayLookahead.toString().toByteArray(),
        replaceExisting = false,
    )
    writeBoundedHttpArtifact(
        control.resolve("kafka-prefetch-at-finite-head"),
        prefetchAtFiniteHead.toString().toByteArray(),
        replaceExisting = false,
    )
    createBenchmarkTopics(bootstrapServers, topics)
    val publication =
        KafkaFundsLedgerPublicationWorker(
            bootstrapServers = bootstrapServers,
            ledgerTopic = topics.ledger,
            positionTopic = topics.position,
            source =
                ArchiveLedgerPublicationSource(
                    configuration = settings.configuration,
                    openSource = {
                        val archive =
                            AeronSplitArchiveSource(
                                listOf(source),
                                settings.clusterId,
                                settings.configuration.resultTopologySha256,
                                targetReplayBytes = replayPageKiB * 1024L,
                                replayReuse = replayReuse,
                                recordReplayStage = replayMetrics.stageTiming?.let { it::record },
                            )
                        BenchmarkLedgerArchive(archive, replayMetrics, if (replayLookahead) followerRing?.let { it::isUsable } else null)
                    },
                    ledgerOnlyReplay = ledgerOnlyReplay,
                    maxTransactionSequences = maxTransactionSequences,
                    openPreencoded = followerRing?.let { it::open },
                ),
            newTopics = true,
            producerFactory =
                KafkaLedgerProducerFactory { brokers, transactionalId ->
                    val delegate = KafkaLedgerPublicationProducerFactory.open(brokers, transactionalId)
                    BenchmarkLedgerProducer(delegate, started, commits, topics)
                },
            frameEncoder = encoder,
            ownershipNamespace = topics.ledger,
            preencodedRecord = followerRing?.let { KafkaPreencodedLedgerRecord(it::record) },
        )
    val publicationEnd =
        publication.use {
            publication.start()
            val readinessDeadline = System.nanoTime() + Duration.ofMinutes(1).toNanos()
            while (!started.get()) {
                check(System.nanoTime() < readinessDeadline) { "Kafka transaction initialization did not finish" }
                Thread.sleep(50)
            }
            benchmarkConsumer(bootstrapServers).use { positions ->
                observeBenchmarkPublication(control, positions, lineage.sourceKey(), commits, replayMetrics, topics.position)
            }
        }

    val audit = verifyCommittedBenchmarkLedger(bootstrapServers, lineage, publicationEnd.committedThrough, topics)
    val report =
        audit +
            mapOf(
                "caughtUpEpochMillis" to publicationEnd.caughtUpEpochMillis,
                "doneObservedEpochMillis" to publicationEnd.doneObservedEpochMillis,
                "catchUpMillisAfterDone" to (publicationEnd.caughtUpEpochMillis - publicationEnd.doneObservedEpochMillis).coerceAtLeast(0L),
                "ledgerPayloadBytes" to publicationEnd.ledgerPayloadBytes,
                "archiveMetrics" to replayMetrics.snapshot(),
                "reusedArchiveReplay" to replayReuse?.snapshot(),
                "followerLedgerRing" to followerRing?.snapshot(),
            )
    writeBoundedHttpArtifact(control.resolve("kafka-report.json"), benchmarkKafkaJson.writeValueAsBytes(report), replaceExisting = false)
}

/** One fresh, disposable follower probe. A lost probe is never reopened for this trial. */
private class BenchmarkFollowerLedgerRing(
    private val control: Path,
    private val nonce: UUID,
    private val settings: SplitTradingNodeSettings,
    private val coalesceArchive: Boolean,
    private val prefetchAtFiniteHead: Boolean,
) {
    private val attempted = AtomicBoolean()
    private val claimed = AtomicBoolean()
    private val matched = LongAdder()
    private val empty = LongAdder()
    private val sequences = LongAdder()
    private val payloadBytes = LongAdder()
    private val waiting = LongAdder()
    private val coalescedReads = LongAdder()
    private val coalescingWaitNanos = LongAdder()
    private val finiteHeadBehindLeaderReads = LongAdder()
    private val fallbackReason = AtomicReference<String?>()

    fun isUsable(): Boolean = claimed.get() && fallbackReason.get() == null

    fun open(): PreencodedArchiveLedger? {
        if (fallbackReason.get() != null) return null
        if (!attempted.compareAndSet(false, true)) {
            disable("follower probe cannot be claimed again")
            return null
        }
        return try {
            val ready = benchmarkKafkaJson.readTree(Files.readAllBytes(control.resolve("follower-ledger-ring-ready.json")))
            val bindingName = "follower-ledger-ready-ring.bin"
            val config = settings.configuration
            val lineage = config.fundsLineage
            val identity =
                FollowerRingIdentity(
                    nonce = nonce,
                    lineageHigh = lineage.high,
                    lineageLow = lineage.low,
                    scopeSha256 = followerLedgerRingScope(config),
                    memberId = 2,
                    leaderId = settings.transport.memberId,
                    term = ready.required("term").longValue(),
                )
            val bootId = UUID.fromString(ready.required("bootId").asText())
            check(
                ready.required("nonce").asText() == nonce.toString() &&
                    ready.required("scopeSha256").asText() == identity.scopeSha256 &&
                    ready.required("memberId").intValue() == identity.memberId &&
                    ready.required("leaderId").intValue() == identity.leaderId &&
                    ready.required("lineageHigh").longValue() == identity.lineageHigh &&
                    ready.required("lineageLow").longValue() == identity.lineageLow &&
                    ready.required("bindingName").asText() == bindingName,
            ) { "follower probe readiness identity differs" }
            val reader = FollowerLedgerRing.open(control.resolve(bindingName), identity)
            val marker =
                mapOf(
                    "nonce" to nonce.toString(),
                    "term" to identity.term,
                    "memberId" to identity.memberId,
                    "leaderId" to identity.leaderId,
                    "bootId" to bootId.toString(),
                )
            writeBoundedHttpArtifact(
                control.resolve("follower-ledger-ring-claimed.json"),
                benchmarkKafkaJson.writeValueAsBytes(marker),
                replaceExisting = false,
            )
            claimed.set(true)
            Cache(reader, lineage)
        } catch (failure: Exception) {
            disable("follower probe could not be opened: ${failure.message}")
            null
        }
    }

    fun record(
        frame: PreencodedLedgerPublicationFrame,
        topic: String,
        sourceKey: String,
    ): ProducerRecord<String, ByteArray> {
        check(topic == BenchmarkLedgerFrameCodec.LEDGER_TOPIC)
        val record = ProducerRecord(topic, 0, sourceKey, frame.payload)
        if (frame.grouped) record.headers().add(BenchmarkLedgerFrameCodec.FORMAT_HEADER, byteArrayOf(1))
        check(BenchmarkLedgerFrameCodec.entryCount(record.headers(), frame.payload, allowFrames = true) == frame.batchCount)
        val header = ByteBuffer.wrap(frame.payload)
        if (frame.grouped) header.int
        check(
            header.long == frame.lineage.high && header.long == frame.lineage.low &&
                header.long == frame.firstSequence && header.long == frame.position.logPosition,
        ) { "preencoded record metadata differs from its verified Archive frame" }
        return record
    }

    fun snapshot(): Map<String, Any?> =
        mapOf(
            "claimed" to claimed.get(),
            "matchedFrames" to matched.sum(),
            "emptyFrames" to empty.sum(),
            "matchedLedgerSequences" to sequences.sum(),
            "matchedPayloadBytes" to payloadBytes.sum(),
            "emptyPolls" to waiting.sum(),
            "archiveCoalescing" to coalesceArchive,
            "prefetchAtFiniteHead" to prefetchAtFiniteHead,
            "coalescedReads" to coalescedReads.sum(),
            "coalescingWaitNanos" to coalescingWaitNanos.sum(),
            "finiteHeadBehindLeaderReads" to finiteHeadBehindLeaderReads.sum(),
            "fallbackReason" to fallbackReason.get(),
        )

    private fun disable(reason: String) {
        if (!fallbackReason.compareAndSet(null, reason)) return
        runCatching {
            writeBoundedHttpArtifact(
                control.resolve("follower-ledger-ring-invalid"),
                reason.toByteArray(),
                replaceExisting = false,
            )
        }
    }

    private inner class Cache(
        private val reader: FollowerLedgerRing.Reader,
        private val lineage: ClusterLineage,
    ) : PreencodedArchiveLedger {
        override val prefetchAtFiniteHead: Boolean get() = this@BenchmarkFollowerLedgerRing.prefetchAtFiniteHead

        private val digest = MessageDigest.getInstance("SHA-256")
        private val pending = ArrayDeque<FollowerLedgerRecord>()
        private var pendingBytes = 0
        private var stalledSince = 0L

        override fun availableThrough(afterPosition: Long): Long =
            validate {
                check(pending.firstOrNull()?.position?.let { it > afterPosition } != false) {
                    "Archive passed an unmatched follower packet"
                }
                var last = collectAvailable(afterPosition)
                if (last == afterPosition) {
                    waiting.increment()
                } else if (coalesceArchive && last - afterPosition < MIN_COALESCED_ARCHIVE_BYTES) {
                    // Limit the idle wait so low-volume and final packets still reach Kafka.
                    val started = System.nanoTime()
                    coalescedReads.increment()
                    while (last - afterPosition < MIN_COALESCED_ARCHIVE_BYTES &&
                        System.nanoTime() - started < MAX_COALESCE_NANOS &&
                        !Thread.currentThread().isInterrupted
                    ) {
                        LockSupport.parkNanos(COALESCE_POLL_NANOS)
                        last = collectAvailable(afterPosition)
                    }
                    coalescingWaitNanos.add(System.nanoTime() - started)
                }
                last
            }

        private fun collectAvailable(afterPosition: Long): Long {
            var last = pending.lastOrNull()?.position ?: afterPosition
            while (pending.size < MAX_BUFFERED_FRAMES && pendingBytes <= MAX_BUFFERED_BYTES - MAX_FRAME_BYTES &&
                last - afterPosition < ARCHIVE_LOOKAHEAD_BYTES
            ) {
                val packet = reader.poll() ?: break
                check(packet.position > afterPosition) { "follower cached position precedes the Archive cursor" }
                pending.addLast(packet)
                pendingBytes += packet.encodedValue?.size ?: 0
                last = packet.position
            }
            return last
        }

        override fun frame(input: RecordedApplicationFrame): PreencodedLedgerPublicationFrame? =
            validate {
                val packet = checkNotNull(pending.removeFirstOrNull()) { "follower omitted an Archive frame" }
                check(packet.matchesArchiveFrame(input, digest)) { "follower frame differs at Archive position ${input.position}" }
                matched.increment()
                val value = packet.encodedValue
                if (value == null) {
                    empty.increment()
                    null
                } else {
                    pendingBytes -= value.size
                    val frame =
                        PreencodedLedgerPublicationFrame(
                            lineage,
                            LedgerPublicationPosition(input.position, packet.lastSequence),
                            packet.firstSequence,
                            packet.canonicalBytes,
                            packet.grouped,
                            value,
                        )
                    sequences.add(frame.batchCount.toLong())
                    payloadBytes.add(value.size.toLong())
                    frame
                }
            }

        override fun archiveRead(
            afterPosition: Long,
            read: SplitArchiveRead,
        ) = validate {
            if (read.caughtUp && read.position > afterPosition && read.position < read.livePosition) {
                finiteHeadBehindLeaderReads.increment()
            }
            if (read.position != afterPosition || read.livePosition - afterPosition < MIN_STALLED_ARCHIVE_BYTES) {
                stalledSince = 0L
            } else {
                val now = System.nanoTime()
                if (stalledSince == 0L) stalledSince = now
                check(now - stalledSince < STALLED_NANOS) { "follower probe stopped while the leader Archive advanced" }
            }
        }

        override fun checkUsable() {
            validate { reader.checkUsable() }
        }

        override fun disable() = this@BenchmarkFollowerLedgerRing.disable("resumed from committed Kafka checkpoint")

        override fun close() {
            pending.clear()
        }

        private inline fun <T> validate(block: () -> T): T =
            try {
                check(fallbackReason.get() == null) { "follower probe already disabled" }
                block()
            } catch (failure: Exception) {
                this@BenchmarkFollowerLedgerRing.disable(failure.message ?: failure.javaClass.simpleName)
                throw failure
            }
    }

    private companion object {
        const val MAX_BUFFERED_FRAMES = 4_096
        const val MAX_BUFFERED_BYTES = 32 * 1024 * 1024
        const val MAX_FRAME_BYTES = 256 * 1024
        const val ARCHIVE_LOOKAHEAD_BYTES = 1024 * 1024L
        const val MIN_COALESCED_ARCHIVE_BYTES = 96 * 1024L
        val MAX_COALESCE_NANOS = TimeUnit.MILLISECONDS.toNanos(50)
        val COALESCE_POLL_NANOS = TimeUnit.MICROSECONDS.toNanos(500)
        const val MIN_STALLED_ARCHIVE_BYTES = 64 * 1024L
        val STALLED_NANOS = TimeUnit.SECONDS.toNanos(2)
    }
}

private fun createBenchmarkTopics(
    bootstrapServers: String,
    topics: LedgerBenchmarkTopics,
) {
    val definitions =
        listOf(
            NewTopic(topics.ledger, 1, 1).configs(
                mapOf(
                    TopicConfig.CLEANUP_POLICY_CONFIG to TopicConfig.CLEANUP_POLICY_DELETE,
                    TopicConfig.RETENTION_MS_CONFIG to "-1",
                    TopicConfig.MAX_MESSAGE_BYTES_CONFIG to (3 * 1024 * 1024).toString(),
                ),
            ),
            NewTopic(topics.position, 1, 1).configs(
                mapOf(TopicConfig.CLEANUP_POLICY_CONFIG to TopicConfig.CLEANUP_POLICY_COMPACT),
            ),
        )
    Admin.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers)).use { admin ->
        admin.createTopics(definitions).all().get(60, TimeUnit.SECONDS)
    }
}

private data class LedgerPageCommit(
    val through: Long,
    val sequences: Int,
    val physicalRecords: Int,
    val groupedRecords: Int,
    val payloadBytes: Long,
    val finishedEpochMillis: Long,
    val transactionNanos: Long,
    val commitNanos: Long,
    val ownershipNanos: Long,
    val enqueueNanos: Long,
    val flushAckNanos: Long,
)

private class BenchmarkLedgerProducer(
    private val delegate: Producer<String, ByteArray>,
    private val started: AtomicBoolean,
    private val commits: ConcurrentLinkedQueue<LedgerPageCommit>,
    private val topics: LedgerBenchmarkTopics,
) : Producer<String, ByteArray> by delegate {
    private var transactionStartedAt = 0L
    private var ownershipNanos = 0L
    private var sequence = 0L
    private var sequences = 0
    private var physicalRecords = 0
    private var groupedRecords = 0
    private var enqueueStartedAt = 0L
    private var flushStartedAt = 0L
    private var flushAckNanos = 0L
    private var payloadBytes = 0L

    override fun initTransactions() {
        delegate.initTransactions()
        started.set(true)
    }

    override fun beginTransaction() {
        transactionStartedAt = System.nanoTime()
        ownershipNanos = 0
        sequences = 0
        physicalRecords = 0
        groupedRecords = 0
        flushStartedAt = 0L
        flushAckNanos = 0L
        payloadBytes = 0
        delegate.beginTransaction()
        enqueueStartedAt = System.nanoTime()
    }

    override fun send(record: ProducerRecord<String, ByteArray>): Future<RecordMetadata> {
        if (record.topic() == topics.position) {
            sequence = ByteBuffer.wrap(record.value()).getLong(Long.SIZE_BYTES)
            val checkpoint = delegate.send(record)
            return object : Future<RecordMetadata> by checkpoint {
                override fun get(
                    timeout: Long,
                    unit: TimeUnit,
                ): RecordMetadata = checkpoint.get(timeout, unit).also { flushAckNanos = System.nanoTime() - flushStartedAt }
            }
        }
        check(record.topic() == topics.ledger)
        val entries = if (topics.grouped) BenchmarkLedgerFrameCodec.entryCount(record.headers(), record.value(), true) else 1
        physicalRecords++
        sequences += entries
        if (entries > 1) groupedRecords++
        payloadBytes += record.value().size
        return delegate.send(record)
    }

    override fun flush() {
        flushStartedAt = System.nanoTime()
        delegate.flush()
    }

    override fun sendOffsetsToTransaction(
        offsets: Map<TopicPartition, OffsetAndMetadata>,
        groupMetadata: ConsumerGroupMetadata,
    ) {
        val start = System.nanoTime()
        delegate.sendOffsetsToTransaction(offsets, groupMetadata)
        ownershipNanos = System.nanoTime() - start
    }

    override fun commitTransaction() {
        val commitStartedAt = System.nanoTime()
        check(flushStartedAt >= enqueueStartedAt && flushAckNanos > 0)
        delegate.commitTransaction()
        val finishedAt = System.nanoTime()
        val page =
            LedgerPageCommit(
                through = sequence,
                sequences = sequences,
                physicalRecords = physicalRecords,
                groupedRecords = groupedRecords,
                payloadBytes = payloadBytes,
                finishedEpochMillis = System.currentTimeMillis(),
                transactionNanos = finishedAt - transactionStartedAt,
                commitNanos = finishedAt - commitStartedAt,
                ownershipNanos = ownershipNanos,
                enqueueNanos = flushStartedAt - enqueueStartedAt,
                flushAckNanos = flushAckNanos,
            )
        commits.add(page)
    }
}

private class ArchiveReplayStageMetrics {
    private val calls = Array(ArchiveReplayStage.entries.size) { LongAdder() }
    private val elapsedNanos = Array(ArchiveReplayStage.entries.size) { LongAdder() }

    fun record(
        stage: ArchiveReplayStage,
        nanos: Long,
    ) {
        elapsedNanos[stage.ordinal].add(nanos)
        calls[stage.ordinal].increment()
    }

    fun snapshot(): Map<String, Map<String, Long>> =
        ArchiveReplayStage.entries.associate { stage ->
            val index = stage.ordinal
            stage.field to mapOf("calls" to calls[index].sum(), "elapsedNanos" to elapsedNanos[index].sum())
        }
}

private class LedgerReplayMetrics(
    val stageTiming: ArchiveReplayStageMetrics?,
) {
    val reads = LongAdder()
    val totalReadNanos = LongAdder()
    val beforeFirstFrameNanos = LongAdder()
    val projectionWindowNanos = LongAdder()
    val emptyReadNanos = LongAdder()
    val readsWithApplicationFrames = LongAdder()
    val applicationFrames = LongAdder()
    val sampledProjectionFrames = LongAdder()
    val sampledProjectionNanos = LongAdder()

    @Volatile var lastRead = SplitArchiveRead(0, false)

    fun snapshot(): Map<String, Any> {
        val read = lastRead
        val totals =
            mapOf(
                "reads" to reads.sum(),
                "totalReadNanos" to totalReadNanos.sum(),
                "beforeFirstFrameNanos" to beforeFirstFrameNanos.sum(),
                "projectionWindowNanos" to projectionWindowNanos.sum(),
                "emptyReadNanos" to emptyReadNanos.sum(),
                "readsWithApplicationFrames" to readsWithApplicationFrames.sum(),
                "applicationFrames" to applicationFrames.sum(),
                "sampledProjectionFrames" to sampledProjectionFrames.sum(),
                "sampledProjectionNanos" to sampledProjectionNanos.sum(),
                "readLogPosition" to read.position,
                "leaderLogPosition" to read.livePosition,
            )
        return stageTiming?.let { totals + ("stageTiming" to it.snapshot()) } ?: totals
    }
}

private class BenchmarkLedgerArchive(
    private val delegate: AeronSplitArchiveSource,
    private val metrics: LedgerReplayMetrics,
    private val useLookahead: (() -> Boolean)? = null,
) : SplitArchiveSource by delegate {
    private var frameNumber = 0L

    override fun read(
        afterPosition: Long,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead = measure(consume) { delegate.read(afterPosition, it) }

    override fun readThrough(
        afterPosition: Long,
        throughPosition: Long,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead =
        measure(consume) {
            if (useLookahead?.invoke() == true) {
                delegate.readThroughWithLookahead(afterPosition, throughPosition, it)
            } else {
                delegate.readThrough(afterPosition, throughPosition, it)
            }
        }

    private fun measure(
        consume: (RecordedApplicationFrame) -> Unit,
        read: ((RecordedApplicationFrame) -> Unit) -> SplitArchiveRead,
    ): SplitArchiveRead {
        val previousFrame = frameNumber
        val readStartedAt = System.nanoTime()
        var sampled = 0L
        var sampledNanos = 0L
        var firstFrameAt = readStartedAt
        val result =
            read { frame ->
                if (frameNumber == previousFrame) firstFrameAt = System.nanoTime()
                frameNumber++
                if (frameNumber % 16 == 0L) {
                    val projectionStartedAt = System.nanoTime()
                    consume(frame)
                    sampledNanos += System.nanoTime() - projectionStartedAt
                    sampled++
                } else {
                    consume(frame)
                }
            }
        val readFinishedAt = System.nanoTime()
        val frames = frameNumber - previousFrame
        metrics.reads.increment()
        metrics.totalReadNanos.add(readFinishedAt - readStartedAt)
        if (frames > 0) {
            // The Archive source collects and verifies an entire page before invoking its first callback.
            metrics.beforeFirstFrameNanos.add(firstFrameAt - readStartedAt)
            metrics.projectionWindowNanos.add(readFinishedAt - firstFrameAt)
            metrics.readsWithApplicationFrames.increment()
        } else {
            metrics.emptyReadNanos.add(readFinishedAt - readStartedAt)
        }
        metrics.applicationFrames.add(frames)
        metrics.sampledProjectionFrames.add(sampled)
        metrics.sampledProjectionNanos.add(sampledNanos)
        metrics.lastRead = result
        return result
    }
}

private data class LedgerPublicationEnd(
    val committedThrough: Long,
    val caughtUpEpochMillis: Long,
    val doneObservedEpochMillis: Long,
    val ledgerPayloadBytes: Long,
)

private data class BrokerLedgerCheckpoint(
    val sequence: Long,
    val logPosition: Long,
) {
    fun follows(previous: BrokerLedgerCheckpoint): Boolean = sequence > previous.sequence && logPosition > previous.logPosition
}

private class LedgerAccountTotal(
    val asset: AssetId,
    var amount: Long = 0L,
)

private fun observeBenchmarkPublication(
    control: Path,
    positions: KafkaConsumer<String, ByteArray>,
    sourceKey: String,
    commits: ConcurrentLinkedQueue<LedgerPageCommit>,
    replayMetrics: LedgerReplayMetrics,
    positionTopic: String,
): LedgerPublicationEnd {
    val done = control.resolve("kafka-done")
    val partition = TopicPartition(positionTopic, 0)
    val partitions = listOf(partition)
    val snapshotTimeout = Duration.ofSeconds(5)
    positions.assign(partitions)
    // The harness just created the position topic. Never infer a missing start with auto.offset.reset.
    positions.seek(partition, 0L)
    var readThroughOffset = 0L
    var checkpoint = BrokerLedgerCheckpoint(0, 0)
    var checkpointObservedEpochMillis = 0L
    var producerRespondedThrough = 0L
    var producerAcknowledgedSequences = 0L
    var producerAcknowledgedKafkaRecords = 0L
    var producerAcknowledgedGroupedRecords = 0L
    var ledgerPayloadBytes = 0L
    var lastCommitEpochMillis = 0L
    var expectedThrough: Long? = null
    var doneObservedEpochMillis = 0L
    var readyPublished = false
    Files.newBufferedWriter(control.resolve("kafka-samples.jsonl"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { writer ->
        while (true) {
            val nextSampleAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            val snapshotRequestedAt = System.currentTimeMillis()
            val throughOffset = positions.endOffsets(partitions, snapshotTimeout).getValue(partition)
            val sampledAt = System.currentTimeMillis()
            check(throughOffset >= readThroughOffset) { "Kafka committed position offset moved backwards" }
            val fetchDeadline = System.nanoTime() + snapshotTimeout.toNanos()
            while (readThroughOffset < throughOffset) {
                check(System.nanoTime() < fetchDeadline) { "Kafka checkpoint fetch timed out at $readThroughOffset of $throughOffset" }
                for (record in positions.poll(Duration.ofMillis(100)).records(partition)) {
                    if (record.offset() >= throughOffset) break
                    val next = decodeCheckpoint(record, sourceKey)
                    check(next.follows(checkpoint)) { "Kafka checkpoint did not advance: previous=$checkpoint, next=$next" }
                    checkpoint = next
                    checkpointObservedEpochMillis = sampledAt
                }
                val fetchedThrough = positions.position(partition, Duration.ofMillis(100))
                check(fetchedThrough >= readThroughOffset) { "Kafka checkpoint reader position moved backwards" }
                if (fetchedThrough > throughOffset) positions.seek(partition, throughOffset)
                readThroughOffset = minOf(fetchedThrough, throughOffset)
            }
            var transactions = 0
            var largestTransactionSequences = 0
            val transactionLatency = sortedMapOf<Long, Int>()
            val commitLatency = sortedMapOf<Long, Int>()
            val ownershipLatency = sortedMapOf<Long, Int>()
            val enqueueLatency = sortedMapOf<Long, Int>()
            val flushAckLatency = sortedMapOf<Long, Int>()

            fun record(
                buckets: MutableMap<Long, Int>,
                nanos: Long,
            ) {
                val upperBoundMicros = (nanos / 100_000 + 1) * 100
                buckets.merge(upperBoundMicros, 1, Int::plus)
            }

            while (true) {
                val page = commits.poll() ?: break
                producerRespondedThrough = maxOf(producerRespondedThrough, page.through)
                producerAcknowledgedSequences += page.sequences
                producerAcknowledgedKafkaRecords += page.physicalRecords
                producerAcknowledgedGroupedRecords += page.groupedRecords
                ledgerPayloadBytes += page.payloadBytes
                lastCommitEpochMillis = page.finishedEpochMillis
                transactions++
                largestTransactionSequences = maxOf(largestTransactionSequences, page.sequences)
                record(transactionLatency, page.transactionNanos)
                record(commitLatency, page.commitNanos)
                record(ownershipLatency, page.ownershipNanos)
                record(enqueueLatency, page.enqueueNanos)
                record(flushAckLatency, page.flushAckNanos)
            }
            val latencySampledAt = System.currentTimeMillis()
            val sample =
                mapOf(
                    "epochMillis" to sampledAt,
                    "snapshotRequestedEpochMillis" to snapshotRequestedAt,
                    "snapshotEndOffset" to throughOffset,
                    "latencySampledEpochMillis" to latencySampledAt,
                    "committedThrough" to checkpoint.sequence,
                    "logPosition" to checkpoint.logPosition,
                    "lastCheckpointObservedEpochMillis" to checkpointObservedEpochMillis,
                    "producerRespondedThrough" to producerRespondedThrough,
                    "producerAcknowledgedSequences" to producerAcknowledgedSequences,
                    "producerAcknowledgedKafkaRecords" to producerAcknowledgedKafkaRecords,
                    "producerAcknowledgedGroupedRecords" to producerAcknowledgedGroupedRecords,
                    "ledgerPayloadBytes" to ledgerPayloadBytes,
                    "lastCommitEpochMillis" to lastCommitEpochMillis,
                    "transactions" to transactions,
                    "largestTransactionSequences" to largestTransactionSequences,
                    "transactionLatencyMicros" to transactionLatency,
                    "commitLatencyMicros" to commitLatency,
                    "ownershipLatencyMicros" to ownershipLatency,
                    "enqueueLatencyMicros" to enqueueLatency,
                    "flushAckLatencyMicros" to flushAckLatency,
                    "archiveMetrics" to replayMetrics.snapshot(),
                )
            writer.appendLine(benchmarkKafkaJson.writeValueAsString(sample))
            writer.flush()
            if (!readyPublished) {
                writeBoundedHttpArtifact(control.resolve("kafka-ready"), byteArrayOf(1), replaceExisting = false)
                readyPublished = true
            }

            if (expectedThrough == null && Files.isRegularFile(done)) {
                val target = Files.readString(done).trim().toLong()
                require(target > 0)
                expectedThrough = target
                doneObservedEpochMillis = System.currentTimeMillis()
            }
            if (expectedThrough != null && checkpoint.sequence >= expectedThrough) {
                check(checkpoint.sequence == expectedThrough) { "Kafka committed past the expected funds ledger prefix" }
                return LedgerPublicationEnd(checkpoint.sequence, checkpointObservedEpochMillis, doneObservedEpochMillis, ledgerPayloadBytes)
            }
            TimeUnit.NANOSECONDS.sleep((nextSampleAt - System.nanoTime()).coerceAtLeast(0L))
        }
    }
}

private fun verifyCommittedBenchmarkLedger(
    bootstrapServers: String,
    lineage: ClusterLineage,
    expectedThrough: Long,
    topics: LedgerBenchmarkTopics,
): Map<String, Any> {
    val waitStartedAt = System.nanoTime()
    val ledger = TopicPartition(topics.ledger, 0)
    val position = TopicPartition(topics.position, 0)
    val partitions = listOf(ledger, position)
    val sourceKey = lineage.sourceKey()
    // EndTxn can reply before the last transaction marker reaches both partitions.
    val brokerEndOffsets =
        benchmarkConsumer(bootstrapServers, isolation = "read_uncommitted").use { log ->
            log.endOffsets(partitions, Duration.ofSeconds(5))
        }
    val typeCounts = sortedMapOf<LedgerTransactionType, Long>()
    val accountTotals = mutableMapOf<String, LedgerAccountTotal>()
    var physicalLedgerRecords = 0L
    var groupedLedgerRecords = 0L
    var verifiedThrough = 0L
    var verifiedLogPosition = 0L
    var checkedCheckpoint = BrokerLedgerCheckpoint(0, 0)
    var verifiedCheckpoints = 0L
    var auditStartedAt = 0L
    benchmarkConsumer(bootstrapServers).use { ledgerReader ->
        val endOffsets = awaitCommittedAuditOffsets(ledgerReader, brokerEndOffsets)
        auditStartedAt = System.nanoTime()
        benchmarkConsumer(bootstrapServers).use { positionReader ->
            val checkpoints = readCheckpoints(positionReader, position, endOffsets.getValue(position), sourceKey).iterator()
            var nextCheckpoint = if (checkpoints.hasNext()) checkpoints.next() else null
            ledgerReader.assign(listOf(ledger))
            val startOffset = ledgerReader.beginningOffsets(listOf(ledger)).getValue(ledger)
            check(startOffset == 0L) { "Kafka retained only part of the benchmark ledger" }
            ledgerReader.seekToBeginning(listOf(ledger))
            for (record in readBenchmarkPartition(ledgerReader, ledger, endOffsets.getValue(ledger))) {
                check(record.key() == sourceKey)
                physicalLedgerRecords++
                val batches = BenchmarkLedgerFrameCodec.decode(record.headers(), record.value(), topics.grouped)
                if (batches.size > 1) groupedLedgerRecords++
                for (batch in batches) {
                    check(
                        batch.lineage == lineage && batch.sequence == verifiedThrough + 1 && batch.followsLogPosition(verifiedLogPosition),
                    ) {
                        "Invalid Kafka ledger after sequence $verifiedThrough at offset ${record.offset()}"
                    }
                    if (checkedCheckpoint.sequence == verifiedThrough) {
                        check(batch.logPosition > checkedCheckpoint.logPosition) {
                            "Kafka checkpoint split an Archive frame: $checkedCheckpoint"
                        }
                    }
                    val checkpoint = nextCheckpoint
                    if (checkpoint != null && checkpoint.sequence == batch.sequence) {
                        check(
                            checkpoint.logPosition == batch.logPosition,
                        ) { "Kafka checkpoint points outside its ledger frame: $checkpoint" }
                        checkedCheckpoint = checkpoint
                        verifiedCheckpoints++
                        nextCheckpoint = if (checkpoints.hasNext()) checkpoints.next() else null
                    }
                    for (transaction in batch.transactions) {
                        typeCounts.merge(transaction.transactionType, 1L, Long::plus)
                        for (posting in transaction.postings) {
                            val total = accountTotals.getOrPut(posting.accountId) { LedgerAccountTotal(posting.assetId) }
                            check(total.asset == posting.assetId)
                            val amount = if (posting.side == LedgerPostingSide.CREDIT) posting.amount.value else -posting.amount.value
                            total.amount = Math.addExact(total.amount, amount)
                        }
                    }
                    verifiedThrough = batch.sequence
                    verifiedLogPosition = batch.logPosition
                }
            }
            check(nextCheckpoint == null) { "Kafka checkpoint refers to an unrecorded ledger sequence: $nextCheckpoint" }
        }
    }
    check(
        verifiedThrough == expectedThrough &&
            checkedCheckpoint.sequence == expectedThrough &&
            checkedCheckpoint.logPosition == verifiedLogPosition,
    ) {
        "Kafka ledger and checkpoint diverged: expected=$expectedThrough, ledger=$verifiedThrough, checkpoint=$checkedCheckpoint"
    }
    check(!topics.grouped || groupedLedgerRecords > 0) { "시험용 묶음 발행 기록을 읽지 못했습니다" }
    return mapOf(
        "committedThrough" to expectedThrough,
        "verifiedThrough" to verifiedThrough,
        "positionThrough" to checkedCheckpoint.sequence,
        "verifiedCheckpoints" to verifiedCheckpoints,
        "lastLogPosition" to verifiedLogPosition,
        "ledgerRecords" to verifiedThrough,
        "physicalLedgerRecords" to physicalLedgerRecords,
        "groupedLedgerRecords" to groupedLedgerRecords,
        "ledgerTopic" to topics.ledger,
        "positionTopic" to topics.position,
        "transactionTypes" to typeCounts.mapKeys { (type, _) -> type.name },
        "accountPostings" to accountTotals.toSortedMap().mapValues { (_, total) -> total.amount },
        "waitForKafkaVisibilitySeconds" to (auditStartedAt - waitStartedAt) / 1_000_000_000.0,
        "auditSeconds" to (System.nanoTime() - auditStartedAt) / 1_000_000_000.0,
    )
}

private fun awaitCommittedAuditOffsets(
    consumer: KafkaConsumer<String, ByteArray>,
    brokerEndOffsets: Map<TopicPartition, Long>,
): Map<TopicPartition, Long> {
    val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
    while (true) {
        val readable = consumer.endOffsets(brokerEndOffsets.keys, Duration.ofSeconds(5))
        if (brokerEndOffsets.all { (partition, offset) -> readable.getValue(partition) >= offset }) return readable
        check(System.nanoTime() < deadline) { "Kafka still has unreadable transaction markers: visible=$readable, log=$brokerEndOffsets" }
        Thread.sleep(100)
    }
}

private fun readCheckpoints(
    consumer: KafkaConsumer<String, ByteArray>,
    partition: TopicPartition,
    throughOffset: Long,
    sourceKey: String,
): Sequence<BrokerLedgerCheckpoint> =
    sequence {
        consumer.assign(listOf(partition))
        consumer.seekToBeginning(listOf(partition))
        var previous = BrokerLedgerCheckpoint(0, 0)
        for (record in readBenchmarkPartition(consumer, partition, throughOffset)) {
            val checkpoint = decodeCheckpoint(record, sourceKey)
            check(checkpoint.follows(previous)) { "Kafka checkpoint did not advance: previous=$previous, next=$checkpoint" }
            yield(checkpoint)
            previous = checkpoint
        }
    }

private fun readBenchmarkPartition(
    consumer: KafkaConsumer<String, ByteArray>,
    partition: TopicPartition,
    throughOffset: Long,
): Sequence<ConsumerRecord<String, ByteArray>> =
    sequence {
        var nextOffset = consumer.position(partition)
        while (nextOffset < throughOffset) {
            // Only wait for broker IO. The caller may spend time auditing the earlier page.
            val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
            var advanced: Long
            do {
                val records = consumer.poll(Duration.ofSeconds(1)).records(partition)
                advanced = consumer.position(partition)
                check(System.nanoTime() < deadline) { "Kafka audit stalled at $partition offset $nextOffset of $throughOffset" }
                for (record in records) {
                    check(record.offset() < throughOffset) { "Kafka appended to $partition after the benchmark stopped" }
                    yield(record)
                }
            } while (advanced == nextOffset)
            nextOffset = advanced
        }
    }

private fun decodeCheckpoint(
    record: ConsumerRecord<String, ByteArray>,
    sourceKey: String,
): BrokerLedgerCheckpoint {
    check(record.key() == sourceKey && record.value().size == 2 * Long.SIZE_BYTES)
    val payload = ByteBuffer.wrap(record.value())
    val logPosition = payload.long
    val sequence = payload.long
    return BrokerLedgerCheckpoint(sequence, logPosition)
}

private fun benchmarkConsumer(
    bootstrapServers: String,
    isolation: String = "read_committed",
): KafkaConsumer<String, ByteArray> {
    val properties =
        mapOf(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers,
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "none",
            ConsumerConfig.ISOLATION_LEVEL_CONFIG to isolation,
            ConsumerConfig.MAX_POLL_RECORDS_CONFIG to 4_096,
        )
    return KafkaConsumer(properties, StringDeserializer(), ByteArrayDeserializer())
}

private fun ClusterLineage.sourceKey(): String = "$high:$low"

internal fun validatePostingCaches(
    grouped: Boolean,
    cachePostings: Boolean,
    cachePostingLengths: Boolean,
) {
    require(!cachePostings || grouped)
    require(cachePostingLengths == cachePostings) { "Kafka posting caches must be enabled or disabled together" }
}
