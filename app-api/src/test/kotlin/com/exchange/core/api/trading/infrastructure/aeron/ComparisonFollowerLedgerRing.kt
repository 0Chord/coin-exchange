package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.identity.BoundedExecutionIdentity
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import java.lang.management.ManagementFactory
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** These fields must also be computed independently by the comparison consumer. */
internal fun followerLedgerRingScope(configuration: SplitTradingConfiguration): String {
    val scope =
        "follower-ledger-ring-v1\n${BoundedExecutionIdentity.artifactSha256}\n" +
            "${BoundedExecutionIdentity.schemaSha256}\n${configuration.resultTopologySha256}\n"
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.US_ASCII)))
}

/** Owns the only encoding worker for the comparison follower. Funds state never waits for it. */
internal class ComparisonFollowerLedgerRing(
    private val configuration: SplitTradingConfiguration,
    private val control: Path,
    private val nonce: UUID,
    private val bootId: String,
    private val recordQueueBursts: Boolean,
    private val appliedQueueCapacity: Int,
    private val writeMarker: (String, Map<String, Any?>) -> Unit,
) : AutoCloseable {
    private data class Generation(
        val identity: FollowerRingIdentity,
        val queue: AppliedFollowerLedgerQueue,
    )

    internal data class Sample(
        val wallStart: Long,
        val cpuStart: Long,
    )

    private data class ServiceCounts(
        val samples: Long = 0L,
        val wallNanos: Long = 0L,
        val cpuNanos: Long = 0L,
    )

    private data class WriterProgress(
        val monotonicNs: Long,
        val cpuNanos: Long,
        val writtenOrdinal: Long,
        val emptyPoll: Boolean,
        val lastSampledWriteNs: Long?,
        val lastSampledWriteOrdinal: Long?,
    )

    private val scopeSha256 = followerLedgerRingScope(configuration)
    private val threadClock = ManagementFactory.getThreadMXBean()
    private val failed = AtomicReference<String?>()
    private val worker = Thread(::run, "funds2-ledger-ring-writer").apply { isDaemon = true }

    @Volatile private var generation: Generation? = null

    @Volatile private var closing = false

    @Volatile private var offeredFrames = 0L

    @Volatile private var writtenFrames = 0L

    @Volatile private var serviceCounts = ServiceCounts()

    @Volatile private var finalWriterCpuNanos: Long? = null

    @Volatile private var writerProgress: WriterProgress? = null

    @Volatile private var firstQueueOverflow: Map<String, Any?>? = null

    @Volatile private var maxSampledAppliedQueueDepth = 0

    @Volatile private var writerFinalizedMonotonicNs: Long? = null

    val invalidated: String? get() = failed.get() ?: generation?.queue?.invalidated
    val bound: Boolean get() = generation != null && invalidated == null

    init {
        require(nonce != UUID(0, 0))
        require(appliedQueueCapacity == 256 || appliedQueueCapacity == 512)
        require(threadClock.isCurrentThreadCpuTimeSupported && threadClock.isThreadCpuTimeEnabled)
    }

    fun start() = worker.start()

    /** Called by the service thread only after an observed leader-1 term and follower role. */
    fun bind(term: Long) {
        if (invalidated != null) return
        val current = generation
        if (current != null) {
            if (current.identity.term != term) invalidate("funds2 term changed")
            return
        }
        val lineage = configuration.fundsLineage
        val identity = FollowerRingIdentity(nonce, lineage.high, lineage.low, scopeSha256, 2, 1, term)
        val onOverflow = if (recordQueueBursts) this::recordQueueOverflow else null
        generation = Generation(identity, AppliedFollowerLedgerQueue(term, capacity = appliedQueueCapacity, onOverflow = onOverflow))
        LockSupport.unpark(worker)
    }

    // Take clocks only once every 64 successful application frames. Compare the same stride in any cost baseline.
    fun beginSample(): Sample? {
        if (invalidated != null || (offeredFrames and 63L) != 0L) return null
        return Sample(System.nanoTime(), threadClock.currentThreadCpuTime)
    }

    fun offer(
        frame: RecordedApplicationFrame,
        batches: List<FollowerLedgerBatchDraft>,
        sample: Sample?,
    ): Boolean {
        val queue = generation?.queue ?: return false
        if (invalidated != null || !queue.offerDrafts(frame, batches)) return false
        offeredFrames++
        if (sample != null) {
            if (recordQueueBursts) maxSampledAppliedQueueDepth = maxOf(maxSampledAppliedQueueDepth, queue.depthOnProducer())
            val counts = serviceCounts
            serviceCounts =
                ServiceCounts(
                    counts.samples + 1,
                    counts.wallNanos + System.nanoTime() - sample.wallStart,
                    counts.cpuNanos + threadClock.currentThreadCpuTime - sample.cpuStart,
                )
        }
        return true
    }

    fun snapshot(): Map<String, Any?> {
        val counts = serviceCounts
        return mapOf(
            "offeredFrames" to offeredFrames,
            "writtenFrames" to writtenFrames,
            "sampledServiceFrames" to counts.samples,
            "sampledServiceCpuNanos" to counts.cpuNanos,
            "sampledServiceWallNanos" to counts.wallNanos,
            "writerCpuNanos" to (finalWriterCpuNanos ?: threadClock.getThreadCpuTime(worker.threadId()).takeIf { it >= 0L }),
            "invalidated" to invalidated,
            "queueBurstDiagnosticsEnabled" to recordQueueBursts,
            "appliedQueueCapacity" to appliedQueueCapacity,
            "maxSampledAppliedQueueDepth" to maxSampledAppliedQueueDepth,
            "appliedQueueOverflow" to firstQueueOverflow,
            "writerFinalizedMonotonicNs" to writerFinalizedMonotonicNs,
        )
    }

    private fun recordQueueOverflow(
        ordinal: Long,
        capacity: Int,
        remainingDepth: Int,
    ) {
        val failedAt = System.nanoTime()
        val progress = writerProgress
        firstQueueOverflow =
            mapOf(
                "epochMillis" to System.currentTimeMillis(),
                "monotonicNs" to failedAt,
                "attemptedOrdinal" to ordinal,
                "depthAtRejectedOffer" to capacity,
                "depthAfterRejectedOffer" to remainingDepth,
                "writtenOrdinalAfterRejectedOffer" to writtenFrames,
                "writerSampleMonotonicNs" to progress?.monotonicNs,
                "writerSampleCpuNanos" to progress?.cpuNanos,
                "writerSampleWrittenOrdinal" to progress?.writtenOrdinal,
                "writerSampleWasEmptyPoll" to progress?.emptyPoll,
                "lastSampledWriteMonotonicNs" to progress?.lastSampledWriteNs,
                "lastSampledWriteOrdinal" to progress?.lastSampledWriteOrdinal,
            )
    }

    private fun recordWriterProgress(
        now: Long,
        emptyPoll: Boolean,
    ) {
        val previous = writerProgress
        writerProgress =
            WriterProgress(
                now,
                threadClock.currentThreadCpuTime,
                writtenFrames,
                emptyPoll,
                if (emptyPoll) previous?.lastSampledWriteNs else now,
                if (emptyPoll) previous?.lastSampledWriteOrdinal else writtenFrames,
            )
    }

    fun invalidate(reason: String) {
        failed.compareAndSet(null, reason)
        generation?.queue?.invalidate(reason)
        LockSupport.unpark(worker)
    }

    private fun run() {
        try {
            while (generation == null && !closing && invalidated == null) LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
            val active = generation ?: return
            if (closing || invalidated != null) return
            val identity = active.identity
            val encoder = BenchmarkLedgerFrameCodec.withCachedPostings()
            FollowerLedgerRing.create(control.resolve(BINDING_NAME), identity, active.queue, encoder).use { writer ->
                if (closing || invalidated != null) return
                writeMarker(
                    READY_MARKER,
                    mapOf(
                        "memberId" to identity.memberId,
                        "leaderId" to identity.leaderId,
                        "term" to identity.term,
                        "nonce" to identity.nonce.toString(),
                        "scopeSha256" to identity.scopeSha256,
                        "bindingName" to BINDING_NAME,
                        "lineageHigh" to identity.lineageHigh,
                        "lineageLow" to identity.lineageLow,
                        "bootId" to bootId,
                        "queueBurstDiagnosticsEnabled" to recordQueueBursts,
                        "appliedQueueCapacity" to active.queue.capacity,
                    ),
                )
                var lastIdleSample: Long? = null
                while (!closing && invalidated == null) {
                    if (writer.pump()) {
                        writtenFrames++
                        if (recordQueueBursts && (writtenFrames and 31L) == 0L) {
                            recordWriterProgress(System.nanoTime(), emptyPoll = false)
                        }
                    } else {
                        if (recordQueueBursts && invalidated == null) {
                            val now = System.nanoTime()
                            val previousIdle = lastIdleSample
                            if (previousIdle == null || now - previousIdle >= IDLE_SAMPLE_INTERVAL_NS) {
                                recordWriterProgress(now, emptyPoll = true)
                                lastIdleSample = now
                            }
                        }
                        LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(50))
                    }
                }
            }
        } catch (error: Exception) {
            invalidate(error.message ?: error.javaClass.simpleName)
        } finally {
            finalWriterCpuNanos = threadClock.currentThreadCpuTime.takeIf { it >= 0L }
            if (recordQueueBursts) writerFinalizedMonotonicNs = System.nanoTime()
            if (!closing) writeMarker(FAILURE_MARKER, snapshot())
        }
    }

    override fun close() {
        closing = true
        LockSupport.unpark(worker)
        worker.join(2_000)
        check(!worker.isAlive) { "funds2 ledger ring writer did not stop" }
    }

    private companion object {
        val IDLE_SAMPLE_INTERVAL_NS = TimeUnit.MILLISECONDS.toNanos(10)
        const val BINDING_NAME = "follower-ledger-ready-ring.bin"
        const val READY_MARKER = "follower-ledger-ring-ready.json"
        const val FAILURE_MARKER = "follower-ledger-ring-failed.json"
    }
}
