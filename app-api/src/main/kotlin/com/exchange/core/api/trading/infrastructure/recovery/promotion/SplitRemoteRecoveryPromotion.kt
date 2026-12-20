package com.exchange.core.api.trading.infrastructure.recovery.promotion

import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.recovery.binding.splitBackupManifestSha256
import com.exchange.core.api.trading.infrastructure.recovery.binding.splitBackupSourceSha256
import com.exchange.core.api.trading.infrastructure.recovery.bundle.RetainedExecutionBundle
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryCut
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.proof.ArchiveRecoveryProof
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemotePrefixProof
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.run.PrimaryProcessFence
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/** 두 역할을 같은 외부 증명으로 준비하고, 마지막에 하나의 기동 허가를 게시한다. */
internal object SplitRemoteRecoveryPromotion {
    private const val TARGET_REQUIRED = "split-promotion-required.bin"
    private const val TARGET_PROOF = "split-promotion-cut.bin"

    fun prepare(
        backupRoot: Path,
        fundsBackupRoot: Path,
        matchingBackupRoot: Path,
        cut: SplitRemoteRecoveryCut,
        fundsTarget: SplitTradingNodeSettings,
        matchingTarget: SplitTradingNodeSettings,
        fence: PrimaryProcessFence,
    ): Long {
        val authorityRoot = realBackupRoot(backupRoot)
        fence.requireBackupAuthority(authorityRoot)
        val fundsBackup = realBackupRoot(fundsBackupRoot)
        val matchingBackup = realBackupRoot(matchingBackupRoot)
        require(fundsBackup == authorityRoot.resolve("funds") && matchingBackup == authorityRoot.resolve("matching")) {
            "두 외부 Archive는 같은 복구 권한 디렉터리에 속해야 합니다"
        }
        val fundsRoot = canonicalTarget(fundsTarget.transport.runRoot)
        val matchingRoot = canonicalTarget(matchingTarget.transport.runRoot)
        require(fundsRoot != matchingRoot && fundsRoot.parent == matchingRoot.parent) { "두 교체 기록은 서로 다른 형제 경로여야 합니다" }
        require(
            listOf(authorityRoot, fundsBackup, matchingBackup).none { root ->
                fundsRoot.startsWith(root) ||
                    matchingRoot.startsWith(root)
            },
        ) {
            "교체 기록을 외부 원본 안에 만들 수 없습니다"
        }
        require(fundsTarget.role == TradingServiceRole.FUNDS && matchingTarget.role == TradingServiceRole.MATCHING)
        require(fundsTarget.configuration.resultTopologySha256 == matchingTarget.configuration.resultTopologySha256)
        require(
            fundsTarget.configuration.topology.fundsManifest.markets
                .map { it.market.marketId.value } == listOf(cut.market),
        )
        requireRoleProof(fundsTarget, cut.funds, cut.authorityEpoch)
        requireRoleProof(matchingTarget, cut.matching, cut.authorityEpoch)
        fence.requireSeparateTargetRoots(listOf(fundsRoot, matchingRoot))
        fence.requireSplitBindings(
            splitBackupSourceSha256(cut.funds.executionManifestSha256, cut.fundsRunId),
            splitBackupSourceSha256(cut.matching.executionManifestSha256, cut.matchingRunId),
        )
        fence.verifyStoppedAndStorageAbsent()

        val cutBytes = cut.encode()
        val claim =
            SplitPromotionClaim(
                nextEpoch = Math.addExact(cut.authorityEpoch, 1),
                cutSha256 = RemoteRecoveryFiles.sha256(cutBytes),
                fundsRoot = fundsRoot,
                fundsIdentity = RemoteRecoveryFiles.sha256(fundsTarget.identityBytes()),
                matchingRoot = matchingRoot,
                matchingIdentity = RemoteRecoveryFiles.sha256(matchingTarget.identityBytes()),
            )
        val claimBytes = claim.encode()
        withStoppedWriter(authorityRoot.resolve(SplitRemoteRecoveryFiles.LOCK_NAME)) {
            withStoppedWriter(fundsBackup.resolve("authority.lock")) {
                withStoppedWriter(matchingBackup.resolve("authority.lock")) matchingWriter@{
                    fence.requireBackupAuthority(authorityRoot)
                    require(SplitRemoteRecoveryFiles.read(authorityRoot).encode().contentEquals(cutBytes)) {
                        "마지막으로 게시한 외부 복구 범위가 다릅니다"
                    }
                    val sourceClaim = authorityRoot.resolve(SplitRemoteRecoveryFiles.CLAIM_NAME)
                    val completion = claim.completion()
                    if (Files.exists(sourceClaim, NOFOLLOW_LINKS)) {
                        requireFileContents(sourceClaim, claimBytes)
                    } else {
                        require(Files.notExists(completion, NOFOLLOW_LINKS))
                        require(Files.notExists(fundsRoot, NOFOLLOW_LINKS) && Files.notExists(matchingRoot, NOFOLLOW_LINKS)) {
                            "두 교체 기록 경로는 아직 사용되지 않아야 합니다"
                        }
                        RemoteRecoveryFiles.writeForced(sourceClaim, claimBytes)
                    }
                    if (Files.exists(completion, NOFOLLOW_LINKS)) {
                        requireFileContents(completion, claimBytes)
                        verifyPreparedRoot(fundsRoot, claim, claimBytes, claim.fundsIdentity)
                        verifyPreparedRoot(matchingRoot, claim, claimBytes, claim.matchingIdentity)
                        return@matchingWriter
                    }
                    prepareRole(fundsBackup, fundsTarget, fundsRoot, cut.funds, claim, claimBytes, cutBytes)
                    prepareRole(matchingBackup, matchingTarget, matchingRoot, cut.matching, claim, claimBytes, cutBytes)
                    fence.verifyStoppedAndStorageAbsent()
                    RemoteRecoveryFiles.writeForced(completion, claimBytes)
                }
            }
        }
        return claim.nextEpoch
    }

    fun requireStartupAllowed(settings: SplitTradingNodeSettings) {
        requiredAuthorityEpoch(settings)
    }

    /** 한쪽 복사만 끝났거나 두 역할의 기동 설정이 달라졌으면 Archive를 열기 전에 거절한다. */
    fun requiredAuthorityEpoch(settings: SplitTradingNodeSettings): Long? {
        val root = settings.transport.runRoot
        val required = root.resolve(TARGET_REQUIRED)
        if (Files.notExists(required, NOFOLLOW_LINKS) && Files.notExists(root.resolve(TARGET_PROOF), NOFOLLOW_LINKS)) return null
        val claimBytes = readSmallFile(required, 16_384)
        val claim = SplitPromotionClaim.decode(claimBytes)
        val funds = settings.role == TradingServiceRole.FUNDS
        val expectedRoot = if (funds) claim.fundsRoot else claim.matchingRoot
        val expectedIdentity = if (funds) claim.fundsIdentity else claim.matchingIdentity
        require(root.toRealPath() == expectedRoot && RemoteRecoveryFiles.sha256(settings.identityBytes()) == expectedIdentity) {
            "교체 역할의 기록 경로나 실행 설정이 복구 권한과 다릅니다"
        }
        requireFileContents(claim.completion(), claimBytes)
        verifyPreparedRoot(claim.fundsRoot, claim, claimBytes, claim.fundsIdentity)
        verifyPreparedRoot(claim.matchingRoot, claim, claimBytes, claim.matchingIdentity)
        return claim.nextEpoch
    }

    private fun requireRoleProof(
        target: SplitTradingNodeSettings,
        proof: RemotePrefixProof,
        authorityEpoch: Long,
    ) {
        val configuration = target.configuration
        val expectedLineage = if (target.role == TradingServiceRole.FUNDS) configuration.fundsLineage else configuration.matchingLineage
        require(target.transport.recoverExisting && !target.transport.clustered && target.transport.archiveFileSyncLevel == 2)
        require(target.resultDeliveryEnabled && configuration.archiveQueryEnabled)
        require(proof.genesisChain && proof.lineage == expectedLineage && proof.clusterId == target.clusterId)
        require(proof.authorityEpoch == authorityEpoch && proof.executionManifestSha256 == splitBackupManifestSha256(target)) {
            "외부 기록의 역할·실행 설정 또는 권한 세대가 다릅니다"
        }
    }

    /** 검증을 마친 경로만 실행 위치로 옮기며, 실패하면 이번 시도에서 만든 임시 경로만 정리한다. */
    private fun prepareRole(
        backup: Path,
        target: SplitTradingNodeSettings,
        root: Path,
        proof: RemotePrefixProof,
        claim: SplitPromotionClaim,
        claimBytes: ByteArray,
        cutBytes: ByteArray,
    ) {
        val retained = RetainedExecutionBundle.verify(backup, target.configuration.topology.fundsManifest)
        require(retained.artifactIndexSha256 == proof.artifactIndexSha256) { "외부 실행물의 지문이 다릅니다" }
        val expectedIdentity = if (target.role == TradingServiceRole.FUNDS) claim.fundsIdentity else claim.matchingIdentity
        if (Files.exists(root, NOFOLLOW_LINKS)) {
            verifyPreparedRoot(root, claim, claimBytes, expectedIdentity)
            RemoteRecoveryPromotion.verifyPreparedSplitArchive(root, proof, target)
            return
        }

        val staging = Files.createTempDirectory(root.parent, ".split-promotion-")
        try {
            RemoteRecoveryFiles.writeForced(staging.resolve(TARGET_REQUIRED), claimBytes)
            RemoteRecoveryPromotion.prepareArchive(backup, staging, proof, logHashStart = 0L) { archive ->
                ArchiveRecoveryProof(archive, target.role, target.configuration)
            }
            RemoteRecoveryFiles.writeForced(staging.resolve(TARGET_PROOF), cutBytes)
            RemoteRecoveryFiles.writeForced(staging.resolve("split-recovery-identity.bin"), target.identityBytes())
            verifyPreparedRoot(staging, claim, claimBytes, expectedIdentity)
            require(Files.notExists(root, NOFOLLOW_LINKS)) { "준비 중 교체 기록 경로가 사용됐습니다" }
            Files.move(staging, root, ATOMIC_MOVE)
            FileChannel.open(root.parent, READ).use { it.force(true) }
        } finally {
            if (Files.exists(staging, NOFOLLOW_LINKS)) {
                Files.walk(staging).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            }
        }
    }

    private fun verifyPreparedRoot(
        root: Path,
        claim: SplitPromotionClaim,
        claimBytes: ByteArray,
        expectedIdentity: String,
    ) {
        require(Files.isDirectory(root, NOFOLLOW_LINKS) && root.toRealPath() == root)
        requireFileContents(root.resolve(TARGET_REQUIRED), claimBytes)
        val proof = readSmallFile(root.resolve(TARGET_PROOF), SplitRemoteRecoveryCut.MAX_BYTES.toLong())
        require(RemoteRecoveryFiles.sha256(proof) == claim.cutSha256) { "교체 기록의 외부 복구 증명이 다릅니다" }
        val identity = readSmallFile(root.resolve("split-recovery-identity.bin"), 1_048_576)
        require(RemoteRecoveryFiles.sha256(identity) == expectedIdentity)
        for (recording in listOf("archive/archive.catalog", "cluster/recording.log")) {
            val file = root.resolve(recording)
            require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) > 0) { "교체 기록이 준비되지 않았습니다: $recording" }
        }
    }

    private fun withStoppedWriter(
        lock: Path,
        prepare: () -> Unit,
    ) {
        FileChannel.open(lock, CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            checkNotNull(channel.tryLock()) { "외부 자료 작성자를 먼저 정지해야 합니다: $lock" }.use { prepare() }
        }
    }

    private fun realBackupRoot(root: Path): Path {
        require(root.isAbsolute && root.normalize() == root && Files.isDirectory(root, NOFOLLOW_LINKS))
        return root.toRealPath()
    }

    private fun canonicalTarget(root: Path): Path {
        require(root.isAbsolute && root.normalize() == root && !Files.isSymbolicLink(root))
        return root.parent.toRealPath().resolve(root.fileName)
    }

    private fun requireFileContents(
        path: Path,
        expected: ByteArray,
    ) {
        require(readSmallFile(path, expected.size.toLong()).contentEquals(expected)) { "외부 복구 권한이 일치하지 않습니다: $path" }
    }

    private fun readSmallFile(
        path: Path,
        limit: Long,
    ): ByteArray {
        require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) in 1..limit) { "외부 복구 기록이 없습니다: $path" }
        val bytes = Files.newInputStream(path).use { it.readNBytes(Math.toIntExact(limit + 1)) }
        require(bytes.size.toLong() in 1..limit) { "외부 복구 기록의 크기가 다릅니다: $path" }
        return bytes
    }

    private data class SplitPromotionClaim(
        val nextEpoch: Long,
        val cutSha256: String,
        val fundsRoot: Path,
        val fundsIdentity: String,
        val matchingRoot: Path,
        val matchingIdentity: String,
    ) {
        init {
            require(nextEpoch > 1)
            require(listOf(cutSha256, fundsIdentity, matchingIdentity).all { it.matches(Regex("[0-9a-f]{64}")) })
            require(fundsRoot.isAbsolute && matchingRoot.isAbsolute && fundsRoot.parent == matchingRoot.parent && fundsRoot != matchingRoot)
            require(fundsRoot.normalize() == fundsRoot && matchingRoot.normalize() == matchingRoot)
            require(listOf(fundsRoot, matchingRoot).none { '\n' in it.toString() })
        }

        fun completion(): Path = fundsRoot.parent.resolve("split-promotion-$cutSha256.complete")

        fun encode(): ByteArray =
            listOf(
                "exchange-split-promotion-v1",
                nextEpoch.toString(),
                cutSha256,
                fundsRoot.toString(),
                fundsIdentity,
                matchingRoot.toString(),
                matchingIdentity,
            ).joinToString("\n").toByteArray(Charsets.UTF_8)

        companion object {
            fun decode(bytes: ByteArray): SplitPromotionClaim {
                val fields = bytes.toString(Charsets.UTF_8).split('\n')
                require(fields.size == 7 && fields[0] == "exchange-split-promotion-v1")
                return SplitPromotionClaim(
                    nextEpoch = fields[1].toLong(),
                    cutSha256 = fields[2],
                    fundsRoot = Path.of(fields[3]),
                    fundsIdentity = fields[4],
                    matchingRoot = Path.of(fields[5]),
                    matchingIdentity = fields[6],
                )
            }
        }
    }
}
