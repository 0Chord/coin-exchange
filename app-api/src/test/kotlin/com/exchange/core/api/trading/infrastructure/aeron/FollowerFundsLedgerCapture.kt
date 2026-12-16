package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.cluster.SplitTradingClusterAdapter
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedClusterFrameParser
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.exchange.core.trading.settlement.ProvedSingleFillLedger
import io.aeron.Image
import io.aeron.cluster.client.AeronCluster
import io.aeron.cluster.codecs.MessageHeaderDecoder
import io.aeron.cluster.codecs.SessionMessageHeaderDecoder
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import io.aeron.cluster.service.ClusteredService
import io.aeron.logbuffer.Header
import org.agrona.DirectBuffer
import java.lang.management.ManagementFactory
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Keeps the bounded parity witness or observes one fixed-term comparison follower. */
internal class FollowerFundsLedgerCapture(
    private val liveRing: ComparisonFollowerLedgerRing? = null,
    private val factsOnly: Boolean = false,
    private val deferSingleFill: Boolean = false,
    private val reuseSettlementPostings: Boolean = false,
) {
    private data class Leader(
        val memberId: Int,
        val term: Long,
    )

    private data class Capture(
        val frame: RecordedApplicationFrame,
        val batches: List<FollowerLedgerBatchDraft>,
    )

    private val captured = ConcurrentLinkedQueue<Capture>()
    private val pending = ArrayList<FollowerLedgerBatchDraft>()

    @Volatile var deferredSingleFills: Long = 0
        private set
    private var capturedFrames = 0
    private var capturedBytes = 0
    private var capturedTransactions = 0
    private var frameTransactions = 0
    private var frameBatches = 0
    private var framePosition = 0L
    private val liveCapture = liveRing != null || factsOnly
    private val factsClock = if (factsOnly) ManagementFactory.getThreadMXBean() else null
    private val factsHeader = if (factsOnly) MessageHeaderDecoder() else null
    private val factsSession = if (factsOnly) SessionMessageHeaderDecoder() else null
    private var factFrames = 0L
    private var ledgerBatches = 0L
    private var ledgerTransactions = 0L
    private var sampledServiceFrames = 0L
    private var sampledServiceCpuNanos = 0L
    private var sampledServiceWallNanos = 0L

    @Volatile private var factsTerm: Long? = null

    @Volatile private var expectedLeader: Leader? = null

    private val liveBound: Boolean get() = liveRing?.bound ?: (readyFactsTerm() != null)

    init {
        require(liveRing == null || !factsOnly)
        require(!deferSingleFill || !factsOnly)
        require(!reuseSettlementPostings || (!factsOnly && !deferSingleFill))
        if (factsClock != null) require(factsClock.isCurrentThreadCpuTimeSupported && factsClock.isThreadCpuTimeEnabled)
    }

    fun readyFactsTerm(): Long? = if (invalidated == null) factsTerm else null

    // Read only from the owning service's terminal checkpoint callback.
    fun factsOnlyCheckpoint(
        bootId: String,
        captureToken: String,
    ): Map<String, Any?> =
        mapOf(
            "memberId" to 2,
            "leaderId" to expectedLeader?.memberId,
            "term" to factsTerm,
            "bootId" to bootId,
            "captureToken" to captureToken,
            "frames" to factFrames,
            "ledgerBatches" to ledgerBatches,
            "ledgerTransactions" to ledgerTransactions,
            "sampledServiceFrames" to sampledServiceFrames,
            "sampledServiceCpuNanos" to sampledServiceCpuNanos,
            "sampledServiceWallNanos" to sampledServiceWallNanos,
            "through" to through,
            "invalidated" to invalidated,
        )

    @Volatile
    var through: Long = 0
        private set

    @Volatile
    var invalidated: String? = null
        private set

    val facts: FundsArchiveFacts =
        object : FundsArchiveFacts {
            override val capturesOrderQueryFacts = false
            override val reusesSettlementPostings = reuseSettlementPostings
            override val defersSingleFillLedger: Boolean get() = deferSingleFill && invalidated == null

            override fun singleFillLedger(
                position: Long,
                fill: ProvedSingleFillLedger,
            ) {
                if (invalidated != null) return
                if (!withinFrame(position, 1)) return
                pending.add(FollowerLedgerBatchDraft(fill))
                frameTransactions++
                deferredSingleFills++
            }

            override fun admission(fact: FundsOrderDispatch) = Unit

            override fun settlement(
                fact: SettlementFact,
                position: Long,
                transactions: List<LedgerTransaction>,
            ) = ledger(position, transactions)

            override fun ledger(
                position: Long,
                transactions: List<LedgerTransaction>,
            ) {
                if (invalidated != null || transactions.isEmpty()) return
                if (!withinFrame(position, transactions.size)) return
                if (transactions.any { it.postings.size > 10 }) {
                    invalidate("follower transaction exceeded its frame or capture bound")
                    return
                }
                if (factsOnly) frameBatches++ else pending.add(FollowerLedgerBatchDraft(transactions.toList()))
                frameTransactions += transactions.size
            }
        }

    private fun withinFrame(
        position: Long,
        transactionCount: Int,
    ): Boolean {
        val transactionLimit = if (liveCapture) MAX_LIVE_TRANSACTIONS else MAX_TRANSACTIONS - capturedTransactions
        if (framePosition == position && transactionCount <= transactionLimit - frameTransactions) return true
        invalidate("follower transaction exceeded its frame or capture bound")
        return false
    }

    fun arm(
        leaderMemberId: Int,
        term: Long,
    ) {
        require(leaderMemberId in 0..1 && term >= 0L)
        check(expectedLeader == null)
        expectedLeader = Leader(leaderMemberId, term)
    }

    fun decorate(
        service: ClusteredService,
        adapter: SplitTradingClusterAdapter,
    ): ClusteredService =
        object : ClusteredService by service {
            private lateinit var cluster: Cluster

            override fun onStart(
                cluster: Cluster,
                snapshotImage: Image?,
            ) {
                this.cluster = cluster
                if ((expectedLeader == null && !liveCapture) || snapshotImage != null || cluster.logPosition() > 0L) {
                    invalidate("capture must start on fresh funds2")
                }
                service.onStart(cluster, snapshotImage)
            }

            override fun onRoleChange(newRole: Cluster.Role) {
                if (newRole != Cluster.Role.FOLLOWER &&
                    (through != 0L || newRole == Cluster.Role.LEADER || liveBound)
                ) {
                    invalidate("funds2 was no longer a follower")
                }
                service.onRoleChange(newRole)
                bindLiveCapture()
            }

            override fun onTerminate(cluster: Cluster) {
                invalidate("funds2 service terminated")
                service.onTerminate(cluster)
            }

            override fun onNewLeadershipTermEvent(
                leadershipTermId: Long,
                logPosition: Long,
                timestamp: Long,
                termBaseLogPosition: Long,
                leaderMemberId: Int,
                logSessionId: Int,
                timeUnit: TimeUnit,
                appVersion: Int,
            ) {
                if (liveCapture && expectedLeader == null && invalidated == null) {
                    if (leaderMemberId == 1 && leadershipTermId >= 0L && timeUnit == TimeUnit.MILLISECONDS) {
                        arm(leaderMemberId, leadershipTermId)
                    } else {
                        invalidate("live funds2 requires a leader-1 term")
                    }
                }
                val expected = if (liveCapture) expectedLeader else checkNotNull(expectedLeader)
                // A joining follower can replay older term markers before it receives any fixture applications.
                if (expected != null && (leadershipTermId >= expected.term || through != 0L || liveBound) &&
                    (expected.memberId != leaderMemberId || expected.term != leadershipTermId)
                ) {
                    invalidate("fixture leader or term changed")
                }
                service.onNewLeadershipTermEvent(
                    leadershipTermId,
                    logPosition,
                    timestamp,
                    termBaseLogPosition,
                    leaderMemberId,
                    logSessionId,
                    timeUnit,
                    appVersion,
                )
                bindLiveCapture()
            }

            private fun bindLiveCapture() {
                if (!liveCapture) return
                val leader = expectedLeader ?: return
                if (invalidated == null && adapter.failure == null && cluster.memberId() == 2 &&
                    cluster.role() == Cluster.Role.FOLLOWER
                ) {
                    if (factsOnly) factsTerm = leader.term else checkNotNull(liveRing).bind(leader.term)
                }
            }

            override fun doBackgroundWork(nowNs: Long): Int {
                if (liveCapture && !liveBound) bindLiveCapture()
                return service.doBackgroundWork(nowNs)
            }

            override fun onSessionMessage(
                session: ClientSession?,
                timestamp: Long,
                buffer: DirectBuffer,
                offset: Int,
                length: Int,
                header: Header,
            ) {
                pending.clear()
                frameTransactions = 0
                frameBatches = 0
                framePosition = header.position()
                if (liveCapture &&
                    (!liveBound || cluster.role() != Cluster.Role.FOLLOWER || length !in 1..MAX_LIVE_FRAME_BYTES || timestamp < 0L)
                ) {
                    invalidate("unexpected application frame before live follower readiness or outside its bound")
                }
                val sample = liveRing?.beginSample()
                val sampleFacts = factsOnly && invalidated == null && (factFrames and 63L) == 0L
                val wallStart = if (sampleFacts) System.nanoTime() else 0L
                val cpuStart = if (sampleFacts) checkNotNull(factsClock).currentThreadCpuTime else 0L
                if (factsOnly && invalidated == null && !factsFrameMatches(session, timestamp, buffer, offset, length)) {
                    invalidate("facts-only follower frame term, time or client session changed")
                }
                service.onSessionMessage(session, timestamp, buffer, offset, length, header)
                if (invalidated != null) return
                if (cluster.memberId() != 2 || cluster.role() != Cluster.Role.FOLLOWER || adapter.failure != null ||
                    adapter.appliedLogPosition != framePosition || framePosition <= through ||
                    (!liveCapture && (capturedFrames == MAX_FRAMES || length < 0 || length > MAX_BYTES - capturedBytes))
                ) {
                    invalidate("follower frame exceeded its capture bound or generation")
                    return
                }

                if (factsOnly) {
                    factFrames++
                    ledgerBatches += frameBatches
                    ledgerTransactions += frameTransactions
                    through = framePosition
                    if (sampleFacts) {
                        sampledServiceFrames++
                        sampledServiceWallNanos += System.nanoTime() - wallStart
                        sampledServiceCpuNanos += checkNotNull(factsClock).currentThreadCpuTime - cpuStart
                    }
                    return
                }

                val sessionHeader = AeronCluster.SESSION_HEADER_LENGTH
                val frame =
                    try {
                        RecordedClusterFrameParser.parse(buffer, offset - sessionHeader, length + sessionHeader, framePosition)
                            as RecordedApplicationFrame
                    } catch (_: RuntimeException) {
                        invalidate("follower callback had no matching Archive session frame")
                        return
                    }
                if (frame.leadershipTermId != expectedLeader?.term || frame.timestamp != timestamp ||
                    (session != null && frame.clusterSessionId != session.id())
                ) {
                    invalidate("follower frame term, time or client session changed")
                    return
                }
                if (liveRing == null) {
                    captured.add(Capture(frame, pending.toList()))
                    capturedTransactions += frameTransactions
                    capturedFrames++
                    capturedBytes += frame.bytes.size
                } else if (!liveRing.offer(frame, pending.toList(), sample)) {
                    invalidate(liveRing.invalidated ?: "live follower frame could not be queued")
                    return
                }
                through = framePosition
                pending.clear()
            }
        }

    private fun factsFrameMatches(
        session: ClientSession?,
        timestamp: Long,
        buffer: DirectBuffer,
        offset: Int,
        length: Int,
    ): Boolean {
        val start = offset - AeronCluster.SESSION_HEADER_LENGTH
        if (start < 0 || offset > buffer.capacity() - length) return false
        val header = checkNotNull(factsHeader).wrap(buffer, start)
        if (header.schemaId() != MessageHeaderDecoder.SCHEMA_ID || header.version() != MessageHeaderDecoder.SCHEMA_VERSION ||
            header.templateId() != SessionMessageHeaderDecoder.TEMPLATE_ID ||
            header.blockLength() != SessionMessageHeaderDecoder.BLOCK_LENGTH
        ) {
            return false
        }
        val input =
            checkNotNull(
                factsSession,
            ).wrap(buffer, start + MessageHeaderDecoder.ENCODED_LENGTH, header.blockLength(), header.version())
        return input.leadershipTermId() == factsTerm && input.timestamp() == timestamp &&
            (session == null || input.clusterSessionId() == session.id())
    }

    /** Compares individual input and ledger bytes, including empty application frames, at one fixed cut. */
    fun verifyThrough(
        source: SplitArchiveSource,
        configuration: SplitTradingConfiguration,
        cut: Long,
        term: Long,
    ): List<LedgerTransaction> {
        check(!liveCapture)
        check(invalidated == null) { "follower capture invalidated: $invalidated" }
        check(term == expectedLeader?.term) { "wrong leader term for follower capture" }
        check(cut in 1..through) { "follower capture did not reach $cut" }
        val expected = captured.takeWhile { it.frame.position <= cut }.iterator()
        val projector = SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureOrderQueryFacts = false)
        val transactions = ArrayList<LedgerTransaction>()
        var position = 0L
        var sequence = 0L
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (position < cut) {
            check(invalidated == null) { "follower capture invalidated: $invalidated" }
            val page =
                source.readThrough(position, cut) { frame ->
                    assertTrue(expected.hasNext(), "follower omitted Archive frame ${frame.position}")
                    val entry = expected.next()
                    assertEquals(frame.position, entry.frame.position)
                    assertEquals(frame.leadershipTermId, entry.frame.leadershipTermId)
                    assertEquals(frame.clusterSessionId, entry.frame.clusterSessionId)
                    assertEquals(frame.timestamp, entry.frame.timestamp)
                    assertContentEquals(frame.bytes, entry.frame.bytes, "input bytes at ${frame.position}")
                    val batches = projector.applyLedger(frame)
                    assertEquals(batches.size, entry.batches.size, "logical batches at ${frame.position}")
                    for ((index, batch) in batches.withIndex()) {
                        val observed =
                            FundsLedgerBatch(configuration.fundsLineage, ++sequence, frame.position, entry.batches[index].materialize())
                        assertContentEquals(
                            FundsLedgerBatchCodec.encode(batch),
                            FundsLedgerBatchCodec.encode(observed),
                            "canonical ledger at ${frame.position}/$sequence",
                        )
                        transactions.addAll(observed.transactions)
                    }
                }
            assertEquals(term, page.leadershipTermId, "leader changed during parity comparison")
            if (page.position == position) {
                check(System.nanoTime() < deadline) { "leader Archive did not reach $cut" }
                Thread.sleep(10)
            }
            position = page.position
        }
        assertEquals(cut, position)
        assertTrue(!expected.hasNext(), "follower capture contained extra application frames")
        check(invalidated == null) { "follower capture invalidated: $invalidated" }
        return transactions
    }

    private fun invalidate(reason: String) {
        if (invalidated == null) invalidated = reason
        liveRing?.invalidate(reason)
        pending.clear()
    }

    private companion object {
        const val MAX_FRAMES = 512
        const val MAX_BYTES = 1_048_576
        const val MAX_TRANSACTIONS = 1_024
        const val MAX_LIVE_TRANSACTIONS = 128
        const val MAX_LIVE_FRAME_BYTES = 16 * 1024
    }
}
