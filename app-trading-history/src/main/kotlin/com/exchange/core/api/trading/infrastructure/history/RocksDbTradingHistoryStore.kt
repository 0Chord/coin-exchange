package com.exchange.core.api.trading.infrastructure.history

import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.api.trading.infrastructure.history.storage.AdmissionIndexCache
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryBatchWriter
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryDatabase
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKey
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ADMISSION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ADMISSION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.COMPLETION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.PREPARATION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.REQUEST_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.RESERVATION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.TRANSACTION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.numberKey
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryReader
import com.exchange.core.api.trading.infrastructure.history.storage.HistorySnapshotSession
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryTransitionEncoder
import com.exchange.core.api.trading.infrastructure.history.storage.PendingHistoryWrites
import com.exchange.core.api.trading.infrastructure.history.storage.TradingHistoryKeyFilter
import com.exchange.core.api.trading.infrastructure.history.storage.TradingHistoryStorageLimits
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.history.TradingHistoryStore
import com.exchange.core.trading.history.TradingHistoryStore.PreparedTradingHistoryBatch
import java.nio.file.Path

/**
 * 한 스레드가 이력을 받아 큐에 넣고, 쓰기 전용 스레드가 순서대로 묶어 저장한다.
 * 대기 중인 overlay로 아직 저장하지 않은 쓰기도 읽을 수 있다. [create]는 WAL도 동기화한다.
 * 내부의 재구성 가능한 인덱스는 호출자가 보관하는 영속 Archive를 복구 원본으로 삼는다.
 * 이 체크포인트를 복원하려면 같은 시점의 현재 상태 체크포인트가 필요하다. 이력만으로는
 * 잔고·활성 주문·거래 소유자를 복원하지 못한다.
 */
class RocksDbTradingHistoryStore private constructor(
    private val storage: HistoryDatabase,
    limits: TradingHistoryStorageLimits,
    onFatal: (Throwable) -> Unit,
    private val rebuildableIndex: Boolean,
) : TradingHistoryStore,
    AutoCloseable {
    private val database = storage.database
    private val writeOptions = storage.writeOptions
    private val codec = TradingHistoryCodec(limits.maximumValueBytes)
    private val writes = PendingHistoryWrites(limits)
    private val knownKeys = TradingHistoryKeyFilter()
    private val admissions = AdmissionIndexCache(limits)
    private val writing = HistoryBatchWriter(storage, limits, writes, onFatal)
    private val monitor = writing.monitor
    private val snapshots = HistorySnapshotSession(storage, limits, knownKeys, codec, writing)
    private val encoder = HistoryTransitionEncoder(limits, codec, ::read, ::canReferenceAdmission)
    private val reader = HistoryReader(codec, ::read) { synchronized(monitor) { checkOperational() } }
    private var maximumAdmissionSequence = 0L
    private var rawAppendUsed = false
    private val writer =
        Thread(writing, "trading-history-writer").apply {
            isDaemon = true
            start()
        }

    /**
     * 소유자가 안전하게 해제할 수 있도록 저장을 마친 연속 구간이다. [create]에서는 해당 WAL도 동기화한다.
     * 재구성 가능한 인덱스의 확인은 로컬 DB의 내구성이 아니라 호출자 Archive에서 복구할 수 있음을 뜻한다.
     */
    override val durableOrdinal: Long
        get() =
            synchronized(monitor) {
                checkOperational()
                writing.committedOrdinal
            }

    internal val pendingBatchCount: Int get() = synchronized(monitor) { writes.pendingCount }
    internal val retainedPendingBytes: Long get() = synchronized(monitor) { writes.pendingBytes }
    internal val cachedAdmissionIndexCount: Int get() = synchronized(monitor) { admissions.size }
    internal val cachedAdmissionIndexBytes: Long get() = synchronized(monitor) { admissions.admissionIndexBytes }
    internal val cachedAdmissionIdentityCount: Int get() = synchronized(monitor) { admissions.identityCount }

    override fun append(batch: TradingHistoryBatch) = appendTransition(batch, null)

    override fun appendPrepared(prepared: PreparedTradingHistoryBatch) =
        guarded {
            prepared.requireOwner(this)
            if (rebuildableIndex) appendTransition(prepared.batch, prepared) else append(prepared.batch)
        }

    /** 현재 도메인 소유자가 만든 전이만 검증된 참조를 재사용할 수 있다. */
    private fun appendTransition(
        batch: TradingHistoryBatch,
        prepared: PreparedTradingHistoryBatch?,
    ) = guarded {
        val ownerProof =
            synchronized(monitor) {
                checkOperational()
                if (prepared == null) rawAppendUsed = true
                prepared?.takeUnless { rawAppendUsed }
            }
        val transition = encoder.encode(batch, ownerProof, maximumAdmissionSequence)
        synchronized(monitor) {
            checkOperational()
            writing.enqueue(transition) {
                for (put in transition.puts) {
                    knownKeys.add(put.key.bytes)
                    if (put.key.bytes[0] == ADMISSION_INDEX) admissions.remember(put.key, put.value)
                }
                batch.admission?.let {
                    admissions.remember(it)
                    maximumAdmissionSequence = maxOf(maximumAdmissionSequence, it.sequence)
                }
            }
        }
    }

    override fun flush(): Long =
        guarded {
            synchronized(monitor) {
                checkOperational()
                writing.awaitDurableLocked(writing.appendedOrdinal)
            }
        }

    override fun awaitDurable(ordinal: Long): Long =
        guarded {
            synchronized(monitor) {
                checkOperational()
                require(ordinal in 0..writing.appendedOrdinal) { "history durability target has not been appended" }
                writing.awaitDurableLocked(ordinal)
            }
        }

    /**
     * 업무 소유자가 멈춘 동안 전체 과거 이력 체크포인트를 스트리밍한다. 메모리는 행 하나 크기로
     * 제한하지만, Snapshot 크기와 소요 시간은 보관한 전체 이력에 비례한다. 마지막의 Snapshot 전용
     * 행은 덮어쓴 이전 값까지 포함한 누적 쓰기 예산을 보존한다.
     * [close]는 마지막 행까지 내보낸 뒤에만 끝나므로 [accept] 안에서 종료 완료를 기다리면 안 된다.
     */
    fun exportSnapshot(accept: (ByteArray, ByteArray) -> Unit): Long = guarded { snapshots.export(accept) }

    /** 비어 있는 새 세대만 Snapshot을 받을 수 있다. 완료 전에는 정상 실행 메서드를 사용할 수 없다. */
    fun beginSnapshotRestore() =
        guarded {
            synchronized(monitor) {
                checkOperational()
                snapshots.beginRestore(writeOptions)
            }
        }

    fun restoreSnapshotEntry(
        key: ByteArray,
        value: ByteArray,
    ) = guarded {
        synchronized(monitor) {
            snapshots.restoreEntry(key, value)
        }
    }

    fun completeSnapshotRestore(expectedOrdinal: Long) =
        guarded {
            synchronized(monitor) {
                maximumAdmissionSequence = snapshots.completeRestore(expectedOrdinal)
            }
        }

    override fun findRequest(
        userId: UserId,
        requestId: String,
    ): AdmissionRequestRecord? = guarded { reader.findRequest(userId, requestId) }

    override fun findAdmission(
        marketId: MarketId,
        orderId: OrderId,
    ): AdmissionRecord? = guarded { reader.findAdmission(marketId, orderId) }

    override fun findAdmission(sequence: Long): AdmissionRecord? = guarded { reader.findAdmission(sequence) }

    override fun findCompletion(sequence: Long): TradingCompletion? = guarded { reader.findCompletion(sequence) }

    override fun findPreparation(preparationId: String): BalancePreparationRecord? = guarded { reader.findPreparation(preparationId) }

    override fun containsTransactionId(id: String): Boolean = guarded { reader.containsTransactionId(id) }

    override fun containsSourceEventId(id: String): Boolean = guarded { reader.containsSourceEventId(id) }

    override fun requests(): Sequence<AdmissionRequestRecord> = scan(REQUEST_DATA, reader::decodeRequest)

    override fun admissions(): Sequence<AdmissionRecord> = scan(ADMISSION_DATA, codec::decodeAdmission)

    override fun completions(): Sequence<TradingCompletion> = scan(COMPLETION_DATA, reader::decodeCompletion)

    override fun preparations(): Sequence<BalancePreparationRecord> = scan(PREPARATION_DATA, codec::decodePreparation)

    override fun reservations(): Sequence<OrderReservation> = scan(RESERVATION_DATA, codec::decodeReservation)

    override fun transactions(): Sequence<LedgerTransaction> = scan(TRANSACTION_DATA, codec::decodeTransaction)

    /** 유효한 원본이 다르면 전체 프레임을 기록하고, 원본이 손상됐으면 실패한다. */
    private fun canReferenceAdmission(record: AdmissionRecord): Boolean {
        synchronized(monitor) {
            writing.checkUsable()
            if (admissions.contains(record)) return true
        }
        val original = read(numberKey(ADMISSION_DATA, record.sequence)) ?: return false
        if (!original.contentEquals(codec.encodeAdmission(record))) {
            check(codec.decodeAdmission(original).sequence == record.sequence) { "history admission sequence mismatch" }
            return false
        }
        synchronized(monitor) { admissions.remember(record) }
        return true
    }

    /** 필터는 부재만 판정한다. 존재할 수 있는 키는 원문 전체를 비교한다. */
    private fun read(key: ByteArray): ByteArray? =
        synchronized(monitor) {
            checkOperational()
            if (!knownKeys.mightContain(key)) {
                null
            } else {
                val wrapped = HistoryKey(key)
                writes[wrapped] ?: admissions[wrapped] ?: database.get(key)?.also {
                    admissions.remember(wrapped, it)
                }
            }
        }

    /** 먼저 flush한 뒤 행마다 단기 iterator를 다시 열어, 순회를 중단해도 네이티브 핸들이 남지 않게 한다. */
    private fun <T> scan(
        prefix: Byte,
        decode: (ByteArray) -> T,
    ): Sequence<T> =
        sequence {
            flush()
            var previous: ByteArray? = null
            while (true) {
                val row =
                    guarded {
                        synchronized(monitor) {
                            writing.checkUsable()
                            storage.nextEntry(prefix, previous)
                        }
                    } ?: break
                previous = row.first
                yield(guarded { decode(row.second) })
            }
        }

    private fun checkOperational() {
        writing.checkUsable()
        snapshots.requireIdle()
    }

    private inline fun <T> guarded(action: () -> T): T =
        try {
            action()
        } catch (error: Throwable) {
            writing.recordFailure(error)
            throw error
        }

    /** 종료 중 인터럽트가 발생해도 자원을 닫고 호출자의 인터럽트 상태를 복원한다. */
    override fun close() = snapshots.closeAfterExport(::closeResources)

    private fun closeResources() {
        synchronized(monitor) { if (writing.closed) return }
        var interrupted = Thread.interrupted()
        try {
            var closeFailure: Throwable? = null
            try {
                flush()
            } catch (error: Throwable) {
                if (error is InterruptedException) interrupted = true
                closeFailure = error
            }
            if (writing.stopAndJoin(writer)) interrupted = true
            check(!writer.isAlive) { "trading history writer did not stop; native handles remain owned by it" }
            synchronized(monitor) {
                writing.markClosed()
                admissions.clear()
                closeFailure = storage.closeAfter(closeFailure)
            }
            closeFailure?.let { throw it }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    companion object {
        fun create(
            directory: Path,
            limits: TradingHistoryStorageLimits = TradingHistoryStorageLimits(),
            onFatal: (Throwable) -> Unit = {
            },
        ): RocksDbTradingHistoryStore = open(directory, limits, onFatal, rebuildable = false)

        /**
         * 자체 WAL이나 강제 동기화가 없는 재생성 가능한 인덱스를 만든다. 호출자는 복구 원본인
         * Archive(fileSyncLevel=2)에 강제 동기화를 마친 커밋 입력만 적용하고, 필요한 로그와 완전한
         * Snapshot을 보존하며, 재시작할 때마다 새 세대를 재구성해야 한다.
         * 작성자의 성공 확인은 저장을 마쳤고 해당 원본에서 복구할 수 있다는 뜻이다.
         * 이 DB를 복구 원본으로 다시 열어서는 안 된다. 독립 사용자는 [create]를 사용한다.
         */
        fun createRebuildableIndex(
            directory: Path,
            limits: TradingHistoryStorageLimits = TradingHistoryStorageLimits(),
            onFatal: (Throwable) -> Unit = {},
        ): RocksDbTradingHistoryStore = open(directory, limits, onFatal, rebuildable = true)

        private fun open(
            directory: Path,
            limits: TradingHistoryStorageLimits,
            onFatal: (Throwable) -> Unit,
            rebuildable: Boolean,
        ): RocksDbTradingHistoryStore =
            HistoryDatabase.open(directory, limits, rebuildable) { storage ->
                RocksDbTradingHistoryStore(storage, limits, onFatal, rebuildable)
            }
    }
}
