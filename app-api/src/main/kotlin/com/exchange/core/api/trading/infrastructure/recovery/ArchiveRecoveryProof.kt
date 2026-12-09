package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.api.trading.infrastructure.aeron.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.RecordedClusterFrame
import com.exchange.core.api.trading.infrastructure.aeron.RecordedReplayCollector
import com.exchange.core.api.trading.infrastructure.aeron.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.history.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.history.FundsRoleSnapshotCodec
import com.exchange.core.api.trading.infrastructure.history.MatchingRoleSnapshotCodec
import com.exchange.core.fee.TradingFeeCalculator
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.order.reservation.BuyOrderFundingQuoteCalculator
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.trading.OrderAdmissionCalculator
import com.exchange.core.trading.OrderSettlementCalculator
import com.exchange.core.trading.SettlementLedgerTransactions
import com.exchange.core.trading.TradingClusterManifest
import com.exchange.core.trading.TradingServiceRole
import com.exchange.core.trading.TradingState
import io.aeron.FragmentAssembler
import io.aeron.Subscription
import io.aeron.archive.client.AeronArchive
import io.aeron.cluster.RecordingLog
import io.aeron.cluster.codecs.MessageHeaderDecoder
import io.aeron.cluster.codecs.NewLeadershipTermEventDecoder
import io.aeron.cluster.codecs.SnapshotMark
import io.aeron.cluster.codecs.SnapshotMarkerDecoder
import io.aeron.logbuffer.FragmentHandler
import io.aeron.logbuffer.FrameDescriptor
import org.agrona.DirectBuffer
import org.agrona.concurrent.UnsafeBuffer
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

internal data class BackupRecordingEntry(
    val recordingId: Long,
    val leadershipTermId: Long,
    val termBaseLogPosition: Long,
    val logPosition: Long,
    val timestamp: Long,
    val serviceId: Int,
    val type: Int,
)

internal data class BackupLogProgress(
    val recordingId: Long,
    val position: Long,
)

internal data class RecoveryTerm(
    val recordingId: Long,
    val leadershipTermId: Long,
    val basePosition: Long,
    val timestamp: Long,
)

internal data class SnapshotProof(
    val entry: BackupRecordingEntry,
    val streamSha256: String,
)

internal data class TailProof(
    val through: Long,
    val terms: List<RecoveryTerm>,
    val chainSha256: String,
    val appliedThrough: Long,
)

/** 유한 범위의 Archive replay는 메시지 경계를 보존하며, 애플리케이션 명령을 전달하지 않는다. */
private class RecoveryReplay(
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
            // 유한 범위의 replay는 이미 끝났을 수 있다.
        }
    }
}

/** 실제로 중지된 Snapshot recording의 앱 체크섬과 금융 불변조건까지 검증한다. */
internal class ArchiveRecoveryProof private constructor(
    private val archive: AeronArchive,
    private val genesisChain: Boolean,
    private val validateApplicationSnapshot: (InputStream, Long) -> Unit,
) {
    constructor(
        archive: AeronArchive,
        manifest: TradingClusterManifest,
    ) : this(
        archive,
        genesisChain = false,
        validateApplicationSnapshot = { input, position ->
            val recovered = BoundedTradingStateCodec().read(input, manifest, position)
            validationOwner().restoreRecoveryState(recovered)
        },
    )

    constructor(
        archive: AeronArchive,
        settings: SplitTradingNodeSettings,
    ) : this(
        archive,
        genesisChain = true,
        validateApplicationSnapshot = { input, position -> validateSplitSnapshot(settings, input, position) },
    )

    private val verifiedSnapshots = hashMapOf<BackupRecordingEntry, SnapshotProof>()

    fun verifySnapshot(entry: BackupRecordingEntry): SnapshotProof =
        verifiedSnapshots.getOrPut(entry) {
            val extent = recordingExtent(entry.recordingId)
            require(extent.first == 0L && extent.second > 0) { "snapshot recording is incomplete" }
            val digest = MessageDigest.getInstance("SHA-256")
            RecoveryReplay(archive, entry.recordingId, 0, extent.second, 31_010 + entry.serviceId + 1).use { replay ->
                var begin = false
                var typeId = -1L
                var frameworkEnd = false

                fun nextHashed(): ByteArray? =
                    replay.next()?.first?.also { bytes ->
                        digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
                        digest.update(bytes)
                    }
                while (!frameworkEnd) {
                    val bytes = checkNotNull(nextHashed()) { "snapshot marker is missing" }
                    val buffer = UnsafeBuffer(bytes)
                    val header = MessageHeaderDecoder().wrap(buffer, 0)
                    require(bytes.size >= MessageHeaderDecoder.ENCODED_LENGTH + header.blockLength())
                    if (header.templateId() == SnapshotMarkerDecoder.TEMPLATE_ID) {
                        val marker =
                            SnapshotMarkerDecoder().wrap(
                                buffer,
                                MessageHeaderDecoder.ENCODED_LENGTH,
                                header.blockLength(),
                                header.version(),
                            )
                        require(marker.logPosition() == entry.logPosition && marker.leadershipTermId() == entry.leadershipTermId)
                        when (marker.mark()) {
                            SnapshotMark.BEGIN -> {
                                require(!begin)
                                begin = true
                                typeId = marker.typeId()
                            }

                            SnapshotMark.END -> {
                                require(begin && marker.typeId() == typeId)
                                frameworkEnd = true
                            }

                            else -> {
                                error("unsupported snapshot marker")
                            }
                        }
                    } else {
                        require(begin) { "snapshot does not begin with a marker" }
                    }
                }
                if (entry.serviceId == 0) {
                    val input =
                        object : InputStream() {
                            private var bytes = ByteArray(0)
                            private var offset = 0

                            override fun read(): Int {
                                while (offset == bytes.size) {
                                    bytes = nextHashed() ?: return -1
                                    offset = 0
                                }
                                return bytes[offset++].toInt() and 0xff
                            }

                            override fun read(
                                target: ByteArray,
                                start: Int,
                                count: Int,
                            ): Int {
                                if (count == 0) return 0
                                while (offset == bytes.size) {
                                    bytes = nextHashed() ?: return -1
                                    offset = 0
                                }
                                val copied = minOf(count, bytes.size - offset)
                                bytes.copyInto(target, start, offset, offset + copied)
                                offset += copied
                                return copied
                            }
                        }
                    validateApplicationSnapshot(input, entry.logPosition)
                } else {
                    require(entry.serviceId == -1 && nextHashed() == null) { "unexpected consensus snapshot tail" }
                }
            }
            SnapshotProof(entry, HexFormat.of().formatHex(digest.digest()))
        }

    /** 백업의 커밋 범위 내 replay도 강제 동기화를 마친 뒤에만 RecordingPos를 전진시킨다.
     * 완전한 메시지를 파싱하며, 관측한 모든 leadership term이 RecordingLog에 있어야 한다.
     */
    fun verifyTail(
        recordingId: Long,
        start: Long,
        upper: Long,
        first: RecoveryTerm,
        metadata: List<BackupRecordingEntry>,
        initialChainSha256: String,
        initialAppliedThrough: Long = 0L,
    ): TailProof {
        require(upper >= start && initialAppliedThrough in 0..start)
        val extent = recordingExtent(recordingId)
        require(extent.first <= start && extent.first == 0L) { "backup must retain its beginning, including genesis" }
        val available = if (extent.second >= 0) extent.second else archive.getRecordingPosition(recordingId)
        require(available >= upper) { "remote archive has not durably recorded the requested prefix" }
        val terms = ArrayList<RecoveryTerm>()
        if (!genesisChain || start > 0L) terms.add(first)
        var chain = initialChainSha256
        var through = start
        var appliedThrough = initialAppliedThrough
        if (upper > start) {
            fun consume(
                bytes: ByteArray,
                position: Long,
            ) {
                require(position in (through + 1)..upper)
                val buffer = UnsafeBuffer(bytes)
                val header = MessageHeaderDecoder().wrap(buffer, 0)
                require(bytes.size >= MessageHeaderDecoder.ENCODED_LENGTH + header.blockLength())
                if (header.templateId() == NewLeadershipTermEventDecoder.TEMPLATE_ID) {
                    val term =
                        NewLeadershipTermEventDecoder().wrap(
                            buffer,
                            MessageHeaderDecoder.ENCODED_LENGTH,
                            header.blockLength(),
                            header.version(),
                        )
                    val previous = terms.lastOrNull()
                    val current = RecoveryTerm(recordingId, term.leadershipTermId(), term.termBaseLogPosition(), term.timestamp())
                    if (previous == null) {
                        require(through == 0L && current.basePosition == 0L)
                    } else {
                        require(current.leadershipTermId > previous.leadershipTermId && current.basePosition >= previous.basePosition)
                    }
                    require(current.basePosition <= position)
                    terms.add(current)
                }
                through = position
                val hash = MessageDigest.getInstance("SHA-256")
                hash.update(chain.toByteArray(Charsets.US_ASCII))
                hash.update(ByteBuffer.allocate(8).putLong(position).array())
                hash.update(bytes)
                chain = HexFormat.of().formatHex(hash.digest())
            }
            if (genesisChain) {
                replaySplit(
                    recordingId = recordingId,
                    start = start,
                    upper = upper,
                    initialLeadershipTermId = first.leadershipTermId.takeIf { start > 0 },
                ) { frame, buffer, offset, length ->
                    val bytes = ByteArray(length)
                    buffer.getBytes(offset, bytes)
                    consume(bytes, frame.position)
                    if (frame is RecordedApplicationFrame) appliedThrough = frame.position
                }
            } else {
                RecoveryReplay(archive, recordingId, start, upper - start, 31_030).use { replay ->
                    while (true) {
                        val (bytes, position) = replay.next() ?: break
                        consume(bytes, position)
                    }
                }
            }
        }
        val recordedTerms = metadata.filter { it.type == RecordingLog.ENTRY_TYPE_TERM && it.recordingId == recordingId }
        var known = 0
        for (term in terms) {
            val recorded = recordedTerms.singleOrNull { it.leadershipTermId == term.leadershipTermId }
            if (recorded != null) {
                require(recorded.termBaseLogPosition == term.basePosition) { "RecordingLog와 재생 임기의 시작 위치가 다릅니다" }
                known++
            } else {
                // 분리 백업의 과거 임기는 genesis부터 검증한 실제 로그 프레임에 있다.
                require(genesisChain) { "recording log does not yet prove the complete term chain" }
            }
        }
        require(known > 0) { "재생 임기와 RecordingLog가 겹치는 구간이 없습니다" }
        return TailProof(through, terms, chain, if (genesisChain) appliedThrough else through)
    }

    /** 검증된 정확한 종단까지만 업무 입력을 돌려준다. Cluster 제어 프레임도 연속성을 검사한다. */
    fun replayApplicationFrames(
        proof: RemotePrefixProof,
        fromPosition: Long,
        accept: (RecordedApplicationFrame) -> Unit,
    ) {
        require(genesisChain && proof.genesisChain && fromPosition in 0..proof.recoverableThrough)
        if (fromPosition == proof.recoverableThrough) return
        val initialTerm = proof.terms.lastOrNull { it.basePosition < fromPosition }
        val through =
            replaySplit(proof.logRecordingId, fromPosition, proof.recoverableThrough, initialTerm?.leadershipTermId) { frame, _, _, _ ->
                if (frame is RecordedApplicationFrame) accept(frame)
            }
        require(through == proof.recoverableThrough) { "split archive replay stopped before the certified bound" }
    }

    private fun replaySplit(
        recordingId: Long,
        start: Long,
        upper: Long,
        initialLeadershipTermId: Long?,
        onMessage: (RecordedClusterFrame, DirectBuffer, Int, Int) -> Unit,
    ): Long {
        val collector =
            RecordedReplayCollector(
                startPosition = start,
                limitPosition = upper,
                retainFrames = false,
                maximumMessageBytes = FrameDescriptor.computeMaxMessageLength(TradingAeronRuntime.TERM_LENGTH_BYTES),
                allowLeadershipChanges = true,
                allowTermPadding = true,
                initialLeadershipTermId = initialLeadershipTermId,
                onValidatedMessage = { frame, buffer, offset, length, _ -> onMessage(frame, buffer, offset, length) },
            )
        RecoveryReplay(archive, recordingId, start, upper - start, 31_030).use { replay ->
            replay.collect(collector)
        }
        return collector.lastCompletedPosition
    }

    fun recordingExtent(recordingId: Long): Pair<Long, Long> {
        var extent: Pair<Long, Long>? = null
        val found = archive.listRecording(recordingId) { _, _, _, _, _, start, stop, _, _, _, _, _, _, _, _, _ -> extent = start to stop }
        require(found == 1)
        return requireNotNull(extent)
    }

    companion object {
        private fun validateSplitSnapshot(
            settings: SplitTradingNodeSettings,
            input: InputStream,
            position: Long,
        ) {
            val configuration = settings.configuration
            when (settings.role) {
                TradingServiceRole.FUNDS -> {
                    val snapshot =
                        FundsRoleSnapshotCodec().read(input, configuration.dispatchConfiguration, position, configuration.resultLimits)
                    val funds = configuration.funds(persistRecoveryLedger = configuration.recoveryLedgerConfigured)
                    funds.restoreFundsRecoveryState(snapshot, configuration.settlementCalculator())
                }

                TradingServiceRole.MATCHING -> {
                    val snapshot = MatchingRoleSnapshotCodec().read(input, configuration.matchingConfiguration, position)
                    configuration.matching().restore(snapshot)
                }

                TradingServiceRole.INTEGRATED -> {
                    error("split role required")
                }
            }
        }

        private fun validationOwner(): TradingState {
            val fee = TradingFeeReserveCalculator()
            val reserve = OrderReservationCalculator(BuyOrderFundingQuoteCalculator(fee))
            return TradingState(
                OrderAdmissionCalculator(reserve),
                OrderSettlementCalculator(
                    OrderFillSettlementCalculator(TradingFeeCalculator(), fee),
                    reserve,
                    fee,
                    SettlementLedgerTransactions(),
                ),
                boundedMode = true,
            )
        }
    }
}
