package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.api.trading.infrastructure.aeron.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.SplitResultDeliveryCommand
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitResult.CONTINUE
import java.nio.file.FileVisitResult.SKIP_SUBTREE
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 두 복사본을 실제 업무 순번과 내용으로 대조한 뒤 보호 위치를 발행한다. */
internal class SplitRemoteRecoveryWriter(
    private val root: Path,
    private val funds: RemoteAeronBackup,
    private val matching: RemoteAeronBackup,
    configuration: SplitTradingConfiguration,
    private val maxRetainedBytes: Long = DEFAULT_MAX_RETAINED_BYTES,
    private val reserveBytes: Long = DEFAULT_RESERVE_BYTES,
) : AutoCloseable {
    private val market =
        configuration.topology.fundsManifest.markets
            .single()
            .market.marketId
    private val authorityId = RemoteRecoveryFiles.sha256(UUID.randomUUID().toString().toByteArray(Charsets.US_ASCII))
    private val orders = SplitOrderDeliveryCodec(configuration.inputContractVersion)
    private val results = SplitResultDeliveryCodec(configuration.inputContractVersion)
    private val dispatches = SplitRecoverySequence()
    private val settlements = SplitRecoverySequence()
    private val fundsReplay = SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureRecoveryFacts = true)
    private val matchingReplay = SplitArchiveProjection(TradingServiceRole.MATCHING, configuration)
    private val ownership: FileChannel
    private var fundsPosition = 0L
    private var matchingPosition = 0L
    private var admitted = 0L
    private var ledgerThrough = 0L
    private var fundsOrigin: String? = null
    private var matchingOrigin: String? = null
    private var published: SplitRemoteRecoveryCut? = null
    private var failed = false
    private var checkedAt = 0L
    private var canAdmit = true

    init {
        require(root.isAbsolute && root.normalize() == root && !Files.isSymbolicLink(root))
        require(funds.settings.authorityEpoch == matching.settings.authorityEpoch)
        require(reserveBytes > SplitRemoteRecoveryCut.MAX_BYTES && reserveBytes < maxRetainedBytes)
        require(maxRetainedBytes <= RemoteRecoveryPromotion.MAX_COPY_BYTES)
        require(funds.settings.runRoot == root.resolve("funds") && matching.settings.runRoot == root.resolve("matching"))
        Files.createDirectories(root)
        ownership = FileChannel.open(root.resolve(SplitRemoteRecoveryFiles.LOCK_NAME), CREATE, WRITE)
        try {
            checkNotNull(ownership.tryLock()) { "외부 복구 위치를 다른 실행이 사용하고 있습니다" }
            require(!Files.exists(root.resolve(SplitRemoteRecoveryFiles.CLAIM_NAME), NOFOLLOW_LINKS))
            require(!Files.exists(root.resolve(SplitRemoteRecoveryFiles.FILE_NAME), NOFOLLOW_LINKS)) {
                "이미 발행한 외부 복구 위치는 명시적으로 승격해야 합니다"
            }
        } catch (failure: Throwable) {
            ownership.close()
            throw failure
        }
    }

    fun certify(): SplitRemoteRecoveryCut? {
        check(!failed && ownership.isOpen)
        checkRetainedCapacity()
        funds.checkHealthy()
        matching.checkHealthy()
        val fundsProof = funds.verifiedRoleProof() ?: return null
        val matchingProof = matching.verifiedRoleProof() ?: return null
        if (published?.funds == fundsProof && published?.matching == matchingProof) return published
        try {
            replayFunds(fundsProof)
            replayMatching(matchingProof)
            if (!fundsReplay.isReady || !matchingReplay.isReady) return null
            if (dispatches.consumed > dispatches.issued || settlements.consumed > settlements.issued) return null
            if (fundsReplay.retiredThrough(market) > dispatches.consumed) return null
            if (matchingReplay.retiredThrough(market) > settlements.consumed) return null
            val progress = SplitRemoteRecoveryProgress(admitted, settlements.issued, settlements.consumed, ledgerThrough)
            val cut =
                SplitRemoteRecoveryCut(
                    authorityEpoch = fundsProof.authorityEpoch,
                    market = market.value,
                    funds = fundsProof,
                    matching = matchingProof,
                    admissionsOpen = canAdmit,
                    fundsRunId = funds.sourceRunId(),
                    matchingRunId = matching.sourceRunId(),
                    fundsOrigin = checkNotNull(fundsOrigin),
                    matchingOrigin = checkNotNull(matchingOrigin),
                    authorityId = authorityId,
                    progress = progress,
                )
            SplitRemoteRecoveryFiles.publish(root, cut)
            published = cut
            return cut
        } catch (failure: Exception) {
            // 재생 중 일부 업무 상태가 적용됐을 수 있다. 이미 발행한 위치까지만 복원할 수 있다.
            failed = true
            throw failure
        }
    }

    private fun checkRetainedCapacity() {
        val now = System.nanoTime()
        if (checkedAt != 0L && now - checkedAt < TimeUnit.MILLISECONDS.toNanos(250)) return
        checkedAt = now
        val used = retainedBytes(root)
        val available = Files.getFileStore(root).usableSpace
        val current = published
        val nextAdmission = used <= maxRetainedBytes - reserveBytes && available >= reserveBytes
        if (current != null && current.admissionsOpen != nextAdmission) {
            val changed = current.copy(admissionsOpen = nextAdmission)
            SplitRemoteRecoveryFiles.publish(root, changed)
            published = changed
        }
        canAdmit = nextAdmission
        check(used < maxRetainedBytes) { "외부 보존 기록이 최대 용량에 도달했습니다: $used / $maxRetainedBytes bytes" }
    }

    private fun replayFunds(proof: RemotePrefixProof) {
        require(proof.recoverableThrough >= fundsPosition)
        if (proof.recoverableThrough == fundsPosition) return
        funds.replayApplicationFrames(proof, fundsPosition) { frame ->
            if (fundsOrigin == null) fundsOrigin = splitRecoveryOrigin(frame)
            val facts = fundsReplay.apply(frame)
            facts.admissions.lastOrNull()?.let { admitted = it.admissionSequence }
            facts.ledger.lastOrNull()?.let { ledgerThrough = it.sequence }
            for (input in facts.admissions) dispatches.issue(input.dispatchSequence, orderDigest(input))
            for (input in facts.cancellations) dispatches.issue(input.dispatchSequence, orderDigest(input))
            for (result in facts.appliedResults) settlements.consume(result.resultSequence, resultDigest(result))
        }
        fundsPosition = proof.recoverableThrough
    }

    private fun replayMatching(proof: RemotePrefixProof) {
        require(proof.recoverableThrough >= matchingPosition)
        if (proof.recoverableThrough == matchingPosition) return
        matching.replayApplicationFrames(proof, matchingPosition) { frame ->
            if (matchingOrigin == null) matchingOrigin = splitRecoveryOrigin(frame)
            val facts = matchingReplay.apply(frame)
            for (result in facts.matching) {
                val input = result.dispatchedInput
                if (input != null) dispatches.consume(input.dispatchSequence, orderDigest(input))
                settlements.issue(result.resultSequence, resultDigest(result))
            }
        }
        matchingPosition = proof.recoverableThrough
    }

    private fun orderDigest(input: FundsOrderDispatch): String =
        RemoteRecoveryFiles.sha256(orders.encode(0, SplitOrderDeliveryCommand.Apply(input)))

    private fun resultDigest(result: MatchingResultEnvelope): String =
        RemoteRecoveryFiles.sha256(results.encode(0, SplitResultDeliveryCommand.Apply(result)))

    override fun close() = ownership.close()

    companion object {
        const val DEFAULT_MAX_RETAINED_BYTES = 8L * 1024 * 1024 * 1024
        const val DEFAULT_RESERVE_BYTES = 512L * 1024 * 1024

        fun retainedBytes(root: Path): Long {
            val fundsDriver = root.resolve("funds/driver")
            val matchingDriver = root.resolve("matching/driver")
            var used = 0L
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        directory: Path,
                        attributes: BasicFileAttributes,
                    ): FileVisitResult = if (directory == fundsDriver || directory == matchingDriver) SKIP_SUBTREE else CONTINUE

                    override fun visitFile(
                        file: Path,
                        attributes: BasicFileAttributes,
                    ): FileVisitResult {
                        if (attributes.isRegularFile) used = Math.addExact(used, attributes.size())
                        return CONTINUE
                    }

                    override fun visitFileFailed(
                        file: Path,
                        failure: IOException,
                    ): FileVisitResult {
                        // 증명 파일을 교체하는 사이 디렉터리 목록에서 본 임시 파일이 사라질 수 있다.
                        if (file != root && failure is NoSuchFileException) return CONTINUE
                        throw failure
                    }
                },
            )
            return used
        }
    }
}

/** 양쪽이 확인한 순번은 지우고, 한쪽에만 있는 지문만 보관한다. */
internal class SplitRecoverySequence {
    private val outstanding = ArrayDeque<String>()
    var issued = 0L
        private set
    var consumed = 0L
        private set

    fun issue(
        sequence: Long,
        digest: String,
    ) {
        require(sequence == Math.addExact(issued, 1)) { "외부 보존 발행 순번이 이어지지 않습니다" }
        if (issued < consumed) verifyNext(digest) else append(digest)
        issued = sequence
    }

    fun consume(
        sequence: Long,
        digest: String,
    ) {
        require(sequence == Math.addExact(consumed, 1)) { "외부 보존 적용 순번이 이어지지 않습니다" }
        if (consumed < issued) verifyNext(digest) else append(digest)
        consumed = sequence
    }

    private fun verifyNext(digest: String) {
        require(outstanding.first() == digest) { "동일 순번의 외부 보존 내용이 다릅니다" }
        outstanding.removeFirst()
    }

    private fun append(digest: String) {
        check(outstanding.size < MAX_UNPAIRED_ENTRIES) { "역할 간 외부 보존 위치 차이가 한도를 넘었습니다" }
        outstanding.addLast(digest)
    }

    private companion object {
        const val MAX_UNPAIRED_ENTRIES = 262_144
    }
}
