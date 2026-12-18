package com.exchange.core.api.trading.infrastructure.history.snapshot

import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.opening.OpeningBalanceResult
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.history.checkpoint.TradingMarketProgressSnapshot
import com.exchange.core.trading.history.checkpoint.TradingRecoveryState
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.execution.TradingIncident
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingResourceLimits
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Instant

/** 지정가부터 만료 주문까지 스냅샷 형식 2~6을 읽고, 상태 복원에 필요한 가장 낮은 버전으로 쓴다. */
class BoundedTradingStateCodec {
    private val reservations = TradingHistoryCodec(64 * 1024)

    fun encodeManifest(manifest: TradingClusterManifest): ByteArray = TradingManifestCodec.encode(manifest)

    fun decodeManifest(bytes: ByteArray): TradingClusterManifest = TradingManifestCodec.decode(bytes)

    fun write(
        state: TradingRecoveryState,
        position: Long,
        target: OutputStream,
    ) {
        require(position >= 0)
        val version = snapshotVersion(state)
        if (version >= POLICY_VERSION) SnapshotTerms(state).verify()
        val digest = MessageDigest.getInstance("SHA-256")
        val checked = DigestOutputStream(SnapshotLimitOutput(target, MAX_SNAPSHOT_BYTES, "bounded"), digest)
        val out = SnapshotOutput(checked)
        out.writeInt(MAGIC)
        out.writeInt(version)
        out.writeLong(position)
        out.blob(encodeManifest(state.manifest))
        state.policySnapshot?.let { out.blob(PolicyCodec.encodeSnapshot(it), PolicyCodec.MAX_SNAPSHOT_BYTES) }
        out.text(state.lifecycle.name)
        out.writeLong(state.lastAdmissionSequence)
        out.writeLong(state.lastPreparationSequence)
        out.writeLong(state.preparationCanonicalBytes)
        out.writeBoolean(state.incident != null)
        state.incident?.let {
            out.writeLong(it.position)
            out.text(it.reason)
        }
        writeFunding(out, state)
        writeOrders(out, state)
        writeCheckpoint(out, state.matching)
        InboxSnapshotCodec.write(out, state.inbox, version)
        out.flush()
        checked.on(false)
        out.write(digest.digest())
        out.writeInt(END)
        out.flush()
    }

    private fun snapshotVersion(state: TradingRecoveryState): Int {
        if (state.policySnapshot != null) return POLICY_VERSION
        require(state.liveOrders.none { it.appliedContext != null }) { "live order terms without policy snapshot" }
        require(
            state.inbox.channels.none { channel ->
                channel.entries.any { it.intent.expectedMarketRevision != null || it.receipt.stamp != null || it.appliedContext != null }
            },
        ) { "request terms without policy snapshot" }
        val hasMarketOrders =
            state.liveOrders.any { it.order.orderType == OrderType.MARKET } ||
                state.inbox.channels.any { channel -> channel.entries.any { it.intent.orderType == OrderType.MARKET } }
        val hasExpiringOrders =
            state.liveOrders.any { it.order.timeInForce == TimeInForce.GTD } ||
                state.inbox.channels.any { channel -> channel.entries.any { it.intent.timeInForce == TimeInForce.GTD } }
        return when {
            hasExpiringOrders -> 5
            hasMarketOrders -> 4
            state.inbox.channels.any { it.cancelEntries.isNotEmpty() } -> 3
            else -> 2
        }
    }

    private fun writeFunding(
        out: SnapshotOutput,
        state: TradingRecoveryState,
    ) {
        out.rows(state.balances) { b ->
            out.text(b.userId.value)
            out.text(b.assetId.value)
            out.writeLong(b.available.value)
            out.writeLong(b.hold.value)
        }
        out.rows(state.feeRevenueByAsset.entries.sortedBy { it.key.value }) { e ->
            out.text(e.key.value)
            out.blob(e.value.toByteArray())
        }
        out.rows(state.usedBalances) { k ->
            out.text(k.userId.value)
            out.text(k.assetId.value)
        }
        out.rows(state.preparations) { r ->
            out.text(r.opening.preparationId)
            out.text(r.opening.userId.value)
            out.text(r.opening.assetId.value)
            out.writeLong(r.opening.amount.value)
            out.text(r.ledgerTransactionId)
            out.writeLong(r.occurredAt.epochSecond)
            out.writeInt(r.occurredAt.nano)
            out.writeBoolean(r.alreadyPrepared)
        }
        out.rows(state.accounts) { out.text(it.value) }
    }

    private fun writeOrders(
        out: SnapshotOutput,
        state: TradingRecoveryState,
    ) {
        out.rows(state.liveOrders) { o ->
            out.writeLong(o.admissionSequence)
            out.writeLong(o.marketAdmissionSequence)
            SnapshotOrderCodec.writeOrder(out, o.order)
            out.blob(reservations.encodeReservation(o.reservation))
            out.text(o.phase.name)
            if (state.policySnapshot != null) SnapshotOrderCodec.writeAppliedContext(out, o.appliedContext)
        }
        out.rows(state.markets) { m ->
            out.text(m.marketId.value)
            out.writeLong(m.lastAssigned)
            out.writeLong(m.executedThrough)
            out.rows(m.pendingAdmissionSequences) { out.writeLong(it) }
        }
    }

    private fun writeCheckpoint(
        out: SnapshotOutput,
        checkpoint: MatchingCheckpoint,
    ) {
        out.rows(checkpoint.markets) { m ->
            out.text(m.marketId.value)
            out.writeLong(m.lastEngineSequence)
            out.rows(m.orders) { o ->
                out.text(o.orderId.value)
                out.text(o.userId.value)
                out.text(o.side.name)
                out.writeLong(o.price.value)
                out.writeLong(o.originalQuantity.value)
                out.writeLong(o.remainingQuantity.value)
            }
        }
    }

    fun read(
        source: InputStream,
        expected: TradingClusterManifest,
        expectedPosition: Long,
    ): TradingRecoveryState {
        val digest = MessageDigest.getInstance("SHA-256")
        val checked = DigestInputStream(SnapshotLimitInput(source, MAX_SNAPSHOT_BYTES, "bounded"), digest)
        val input = SnapshotInput(checked, "bounded")
        require(input.readInt() == MAGIC) { "unsupported bounded snapshot" }
        val version = input.readInt()
        require(version in 2..POLICY_VERSION) { "unsupported bounded snapshot" }
        require(input.readLong() == expectedPosition) { "snapshot framework position differs" }
        val manifest = decodeManifest(input.blob(MAX_MANIFEST_BYTES))
        require(manifest == expected) { "snapshot execution manifest differs" }
        val policy =
            if (version >= POLICY_VERSION) PolicyCodec.decodeSnapshot(input.blob(PolicyCodec.MAX_SNAPSHOT_BYTES)) else null
        val limits = manifest.limits
        val lifecycle = TradingLifecycle.valueOf(input.text())
        val lastAdmission = input.readLong()
        val lastPreparation = input.readLong()
        val preparationBytes = input.readLong()
        val incident = if (input.readBoolean()) TradingIncident(input.readLong(), input.text()) else null
        val balances =
            input.rows(limits.maxBalanceKeys) {
                Balance(UserId(input.text()), AssetId(input.text()), Amount(input.readLong()), Amount(input.readLong()))
            }
        val feeRows = input.rows(limits.maxAssets) { AssetId(input.text()) to BigInteger(input.blob(64)) }
        require(feeRows.map { it.first }.distinct().size == feeRows.size)
        val used = input.rows(limits.maxBalanceKeys) { TradingBalanceKey(UserId(input.text()), AssetId(input.text())) }
        val preparations = readPreparations(input, limits)
        val accounts = input.rows(limits.maxAccounts) { UserId(input.text()) }
        val live = readLiveOrders(input, limits, version)
        val markets = readMarkets(input, limits)
        val matching = readCheckpoint(input, limits)
        val inbox = InboxSnapshotCodec.read(input, limits, version)
        checked.on(false)
        val expectedDigest = ByteArray(32).also(input::readFully)
        require(MessageDigest.isEqual(digest.digest(), expectedDigest)) { "bounded snapshot checksum differs" }
        require(input.readInt() == END && input.read() == -1) { "bounded snapshot footer differs" }
        return TradingRecoveryState(
            manifest,
            lifecycle,
            balances,
            feeRows.toMap(),
            used,
            preparations,
            accounts,
            live,
            markets,
            matching,
            inbox,
            lastAdmission,
            lastPreparation,
            preparationBytes,
            incident,
            policy,
        ).also { if (version >= POLICY_VERSION) SnapshotTerms(it).verify() }
    }

    private fun readPreparations(
        input: SnapshotInput,
        limits: TradingResourceLimits,
    ): List<OpeningBalanceResult> =
        input.rows(limits.maxPreparations) {
            val opening = OpeningBalance(input.text(), UserId(input.text()), AssetId(input.text()), Amount(input.readLong()))
            OpeningBalanceResult(
                opening,
                input.text(),
                Instant.ofEpochSecond(input.readLong(), input.readInt().toLong()),
                input.readBoolean(),
            )
        }

    private fun readLiveOrders(
        input: SnapshotInput,
        limits: TradingResourceLimits,
        version: Int,
    ): List<TradingLiveOrderSnapshot> =
        input.rows(limits.maxActiveOrders) {
            TradingLiveOrderSnapshot(
                input.readLong(),
                input.readLong(),
                SnapshotOrderCodec.readOrder(input, version),
                reservations.decodeReservation(input.blob(64 * 1024)),
                LiveOrderPhase.valueOf(input.text()),
                SnapshotOrderCodec.readAppliedContext(input, version),
            )
        }

    private fun readMarkets(
        input: SnapshotInput,
        limits: TradingResourceLimits,
    ): List<TradingMarketProgressSnapshot> =
        input.rows(limits.maxMarkets) {
            TradingMarketProgressSnapshot(
                MarketId(input.text()),
                input.readLong(),
                input.readLong(),
                input.rows(limits.maxPendingOrders) { input.readLong() },
            )
        }

    private fun readCheckpoint(
        input: SnapshotInput,
        limits: TradingResourceLimits,
    ): MatchingCheckpoint {
        val books =
            input.rows(limits.maxMarkets) {
                val marketId = MarketId(input.text())
                val sequence = input.readLong()
                MatchingCheckpoint.Market(
                    marketId,
                    sequence,
                    input.rows(limits.maxActiveOrders) {
                        MatchingCheckpoint.Order(
                            OrderId(input.text()),
                            UserId(input.text()),
                            Side.valueOf(input.text()),
                            Price(input.readLong()),
                            Quantity(input.readLong()),
                            Quantity(input.readLong()),
                        )
                    },
                )
            }
        return MatchingCheckpoint(books)
    }

    companion object {
        const val MAX_MANIFEST_BYTES = com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec.MAX_MANIFEST_BYTES
        private const val MAX_SNAPSHOT_BYTES =
            128L * 1024 * 1024
        internal const val POLICY_VERSION = 6
        private const val MAGIC = 0x42545350
        private const val END = 0x454e4432
    }
}
