package com.exchange.core.api.trading.infrastructure.recovery.run

import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.recovery.binding.splitBackupManifestSha256
import com.exchange.core.api.trading.infrastructure.recovery.binding.splitBackupSourceSha256
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryCut
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant

/** 개발용 차단 증거는 원래의 모든 거래 JVM이 살아 있을 때 수집한다.
 * 장애 이후에 전달한 boolean은 허용하지 않는다. 이 증거가 보장하는 범위는 로컬 프로세스와
 * 볼륨의 격리까지이며, 운영에서는 장애 영역을 가로지르는 인프라 차단이 필요하다.
 */
internal class PrimaryProcessFence private constructor(
    private val primaries: List<Primary>,
    private val backupAuthority: BackupAuthority? = null,
) {
    private data class Primary(
        val pid: Long,
        val startedAt: Instant,
        val root: Path,
        val splitManifestSha256: String? = null,
    )

    private data class BackupAuthority(
        val root: Path,
        val fileKeySha256: String,
        val authorityId: String,
    ) {
        init {
            require(root.isAbsolute && root.normalize() == root)
            require(fileKeySha256.matches(SHA256) && authorityId.matches(SHA256))
        }

        companion object {
            fun identify(
                backupRoot: Path,
                cut: SplitRemoteRecoveryCut,
            ): BackupAuthority {
                require(backupRoot.isAbsolute && backupRoot.normalize() == backupRoot && Files.isDirectory(backupRoot, NOFOLLOW_LINKS))
                val root = backupRoot.toRealPath()
                val attributes = Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                val fileKey = requireNotNull(attributes.fileKey()) { "외부 복구 권한 디렉터리의 파일시스템 식별자가 필요합니다" }
                val fileKeySha256 = RemoteRecoveryFiles.sha256(fileKey.toString().toByteArray(Charsets.UTF_8))
                return BackupAuthority(root, fileKeySha256, cut.authorityId)
            }
        }
    }

    fun requireBackupAuthority(backupRoot: Path) {
        val cut = SplitRemoteRecoveryFiles.read(backupRoot)
        require(backupAuthority == BackupAuthority.identify(backupRoot, cut)) {
            "원래 거래 노드에 연결한 외부 복구 권한 디렉터리가 아닙니다"
        }
    }

    fun verifyStoppedAndStorageAbsent() {
        for (primary in primaries) {
            val current = ProcessHandle.of(primary.pid).orElse(null)
            require(current == null || !current.isAlive) {
                if (current?.info()?.startInstant()?.orElse(null) == primary.startedAt) {
                    "original primary process is still alive: ${primary.pid}"
                } else {
                    "original primary PID has been reused; fencing is ambiguous: ${primary.pid}"
                }
            }
            require(Files.notExists(primary.root, NOFOLLOW_LINKS)) { "original primary storage absence is unconfirmed: ${primary.root}" }
        }
    }

    fun requireSeparateTargetRoots(targets: Collection<Path>) {
        for (primary in primaries) {
            val original = primary.root
            require(targets.none { target -> target.startsWith(original) || original.startsWith(target) }) {
                "교체 경로와 원래 분리 기록 경로가 겹칩니다"
            }
        }
    }

    fun requireSplitBindings(
        fundsManifestSha256: String,
        matchingManifestSha256: String,
    ) {
        require(primaries.map { it.splitManifestSha256 }.toSet() == setOf(fundsManifestSha256, matchingManifestSha256)) {
            "차단한 두 역할이 외부 복구 기록의 실행 설정과 다릅니다"
        }
    }

    fun saveSplit(
        path: Path,
        machineSha256: String,
    ) {
        require(primaries.size == 2 && primaries.all { it.splitManifestSha256 != null })
        val authority = requireNotNull(backupAuthority)
        require(machineSha256.matches(Regex("[0-9a-f]{64}")))
        require(path.isAbsolute && path.normalize() == path && !Files.isSymbolicLink(path))
        val parent = path.parent.toRealPath()
        require(primaries.none { parent.startsWith(it.root) }) { "원래 거래 볼륨 밖에 차단 증거를 저장해야 합니다" }
        val evidence = parent.resolve(path.fileName)
        val ordered = primaries.sortedBy { it.root }

        val body = ByteArrayOutputStream()
        DataOutputStream(body).use { output ->
            output.writeUTF(SPLIT_FENCE_FORMAT)
            output.writeUTF(machineSha256)
            output.writeUTF(authority.root.toString())
            output.writeUTF(authority.fileKeySha256)
            output.writeUTF(authority.authorityId)
            for (primary in ordered) {
                output.writeLong(primary.pid)
                output.writeLong(primary.startedAt.epochSecond)
                output.writeInt(primary.startedAt.nano)
                output.writeUTF(primary.root.toString())
                output.writeUTF(requireNotNull(primary.splitManifestSha256))
            }
        }
        val bytes = body.toByteArray()
        val digest = RemoteRecoveryFiles.sha256(bytes)
        val encoded = bytes + digest.toByteArray(Charsets.US_ASCII)
        require(encoded.size <= MAX_SPLIT_FENCE_BYTES)
        saveAndBindBackupAuthority(ordered, authority, evidence, digest, encoded)
    }

    companion object {
        private const val SPLIT_FENCE_FORMAT = "exchange-split-primary-fence-v3"
        private const val BACKUP_BINDING_FORMAT = "exchange-split-backup-authority-v2"
        private val SHA256 = Regex("[0-9a-f]{64}")
        private const val BACKUP_BINDING = "split-backup-authority.bin"
        private const val BACKUP_BINDING_PENDING = "split-backup-authority.pending"
        private const val BACKUP_BINDING_LOCK = "split-backup-authority.lock"
        private const val RUNNING_OWNER = "split-running-owner.bin"
        private const val MAX_SPLIT_FENCE_BYTES = 16_384
        private const val HASH_LENGTH = 64

        fun requireUnboundStartup(settings: SplitTradingNodeSettings) {
            val root = settings.transport.runRoot
            require(
                Files.notExists(root.resolve(BACKUP_BINDING), NOFOLLOW_LINKS) &&
                    Files.notExists(root.resolve(BACKUP_BINDING_PENDING), NOFOLLOW_LINKS),
            ) { "외부 복구 권한의 원래 실행은 새 프로세스로 재기동할 수 없습니다" }
        }

        fun recordRunningOwner(settings: SplitTradingNodeSettings) {
            val root = settings.transport.runRoot
            withBindingLock(root.resolve(BACKUP_BINDING_LOCK)) {
                requireUnboundStartup(settings)
                val process = ProcessHandle.current()
                val started = process.info().startInstant().orElseThrow()
                RemoteRecoveryFiles.writeForced(root.resolve(RUNNING_OWNER), ownerBytes(process.pid(), started))
            }
        }

        private fun ownerBytes(
            pid: Long,
            started: Instant,
        ): ByteArray = "$pid\n$started".toByteArray(Charsets.US_ASCII)

        fun boundAuthorityId(settings: SplitTradingNodeSettings): String? {
            val root = settings.transport.runRoot
            val marker = root.resolve(BACKUP_BINDING)
            if (Files.notExists(marker, NOFOLLOW_LINKS)) return null
            val roleRoot = root.toRealPath()
            val runId = requireNotNull(settings.transport.runId)
            val source = splitBackupSourceSha256(splitBackupManifestSha256(settings), runId)
            val binding = roleRoot to source
            return DataInputStream(ByteArrayInputStream(readChecksumFile(marker))).use { input ->
                require(input.readUTF() == BACKUP_BINDING_FORMAT)
                val authority = readAuthority(input)
                val evidence = Path.of(input.readUTF())
                val expectedDigest = input.readUTF()
                val bindings = List(2) { Path.of(input.readUTF()) to input.readUTF() }
                require(bindings.map { it.first }.distinct().size == 2 && binding in bindings && input.read() == -1) {
                    "분리 실행 경로가 외부 복구 권한과 다릅니다"
                }
                require(evidence.isAbsolute && evidence.normalize() == evidence)
                require(RemoteRecoveryFiles.sha256(readChecksumFile(evidence)) == expectedDigest) {
                    "외부 복구 권한이 저장된 프로세스 차단 증거와 다릅니다"
                }
                authority.authorityId
            }
        }

        fun captureSplit(
            processesAndSettings: List<Pair<Process, SplitTradingNodeSettings>>,
            backupRoot: Path,
        ): PrimaryProcessFence =
            captureSplitHandles(processesAndSettings.map { (process, settings) -> process.toHandle() to settings }, backupRoot)

        fun captureSplitHandles(
            primariesAndSettings: List<Pair<ProcessHandle, SplitTradingNodeSettings>>,
            backupRoot: Path,
        ): PrimaryProcessFence {
            require(primariesAndSettings.size == 2)
            require(primariesAndSettings.map { it.second.role }.toSet() == setOf(TradingServiceRole.FUNDS, TradingServiceRole.MATCHING))
            val primaries =
                primariesAndSettings.map { (handle, settings) ->
                    val root = settings.transport.runRoot
                    require(root.isAbsolute && root.normalize() == root && Files.isDirectory(root, NOFOLLOW_LINKS))
                    val identity = root.resolve("split-recovery-identity.bin")
                    require(Files.isRegularFile(identity, NOFOLLOW_LINKS))
                    require(Files.size(identity) in 1..1_048_576 && Files.readAllBytes(identity).contentEquals(settings.identityBytes())) {
                        "원래 분리 노드의 기록과 실행 설정이 다릅니다"
                    }
                    val runId = requireNotNull(settings.transport.runId)
                    val binding = splitBackupSourceSha256(splitBackupManifestSha256(settings), runId)
                    val started = handle.info().startInstant().orElseThrow()
                    Primary(handle.pid(), started, root.toRealPath(), binding).also(::requireRunningOwner)
                }
            val cut = SplitRemoteRecoveryFiles.read(backupRoot)
            val authority = BackupAuthority.identify(backupRoot, cut)
            require(primaries.none { authority.root.startsWith(it.root) || it.root.startsWith(authority.root) }) {
                "원래 거래 볼륨과 외부 복구 권한 경로가 겹칩니다"
            }
            val fence = splitFence(primaries, authority)
            fence.requireSplitBindings(
                splitBackupSourceSha256(cut.funds.executionManifestSha256, cut.fundsRunId),
                splitBackupSourceSha256(cut.matching.executionManifestSha256, cut.matchingRunId),
            )
            return fence
        }

        /** 차단 근거를 영속화하기 전에는 WAS에 백업 연결을 게시할 수 없다. */
        private fun saveAndBindBackupAuthority(
            primaries: List<Primary>,
            authority: BackupAuthority,
            evidence: Path,
            evidenceDigest: String,
            evidenceBytes: ByteArray,
        ) {
            val binding = ByteArrayOutputStream()
            DataOutputStream(binding).use { output ->
                output.writeUTF(BACKUP_BINDING_FORMAT)
                output.writeUTF(authority.root.toString())
                output.writeUTF(authority.fileKeySha256)
                output.writeUTF(authority.authorityId)
                output.writeUTF(evidence.toString())
                output.writeUTF(evidenceDigest)
                for (primary in primaries) {
                    output.writeUTF(primary.root.toString())
                    output.writeUTF(requireNotNull(primary.splitManifestSha256))
                }
            }
            val body = binding.toByteArray()
            val expected = body + RemoteRecoveryFiles.sha256(body).toByteArray(Charsets.US_ASCII)
            require(expected.size <= MAX_SPLIT_FENCE_BYTES)
            val evidenceLock = evidence.resolveSibling(evidence.fileName.toString() + ".lock")
            withBindingLock(primaries[0].root.resolve(BACKUP_BINDING_LOCK)) {
                withBindingLock(primaries[1].root.resolve(BACKUP_BINDING_LOCK)) {
                    withBindingLock(evidenceLock) {
                        val cut = SplitRemoteRecoveryFiles.read(authority.root)
                        require(BackupAuthority.identify(authority.root, cut) == authority)
                        requireSameOrAbsent(evidence, evidenceBytes)
                        for (primary in primaries) {
                            requireRunningOwner(primary)
                            requireSameOrAbsent(primary.root.resolve(BACKUP_BINDING_PENDING), expected)
                            requireSameOrAbsent(primary.root.resolve(BACKUP_BINDING), expected)
                        }
                        for (primary in primaries) persistExact(primary.root.resolve(BACKUP_BINDING_PENDING), expected)
                        persistExact(evidence, evidenceBytes)
                        for (primary in primaries) persistExact(primary.root.resolve(BACKUP_BINDING), expected)
                    }
                }
            }
        }

        private fun requireRunningOwner(primary: Primary) {
            val process = ProcessHandle.of(primary.pid).orElseThrow()
            val owner = primary.root.resolve(RUNNING_OWNER)
            val expected = ownerBytes(primary.pid, primary.startedAt)
            require(
                process.isAlive && process.info().startInstant().orElse(null) == primary.startedAt &&
                    Files.isRegularFile(owner, NOFOLLOW_LINKS) && Files.size(owner) == expected.size.toLong() &&
                    Files.newInputStream(owner, NOFOLLOW_LINKS).use { it.readNBytes(expected.size + 1) }.contentEquals(expected),
            ) { "차단 증거를 만들 프로세스가 현재 거래 기록의 소유자가 아닙니다" }
        }

        private fun requireSameOrAbsent(
            path: Path,
            expected: ByteArray,
        ) {
            if (Files.notExists(path, NOFOLLOW_LINKS)) return
            require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == expected.size.toLong())
            val existing = Files.newInputStream(path).use { it.readNBytes(expected.size + 1) }
            require(existing.contentEquals(expected)) { "다른 외부 복구 권한 또는 차단 증거가 이미 연결됐습니다: $path" }
        }

        private fun persistExact(
            path: Path,
            bytes: ByteArray,
        ) {
            if (Files.notExists(path, NOFOLLOW_LINKS)) {
                RemoteRecoveryFiles.writeForced(path, bytes)
                return
            }
            requireSameOrAbsent(path, bytes)
            FileChannel.open(path, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
            FileChannel.open(path.parent, READ).use { it.force(true) }
        }

        private fun withBindingLock(
            path: Path,
            bind: () -> Unit,
        ) {
            FileChannel.open(path, CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
                checkNotNull(channel.tryLock()) { "다른 실행이 외부 복구 권한을 연결하고 있습니다" }.use { bind() }
            }
        }

        fun loadSplit(
            path: Path,
            machineSha256: String,
        ): PrimaryProcessFence {
            require(path.isAbsolute && path.normalize() == path)
            return DataInputStream(ByteArrayInputStream(readChecksumFile(path))).use { input ->
                require(input.readUTF() == SPLIT_FENCE_FORMAT && input.readUTF() == machineSha256) {
                    "원래 거래 호스트에서만 프로세스 상태를 확인할 수 있습니다"
                }
                val authority = readAuthority(input)
                val nodes =
                    List(2) {
                        val pid = input.readLong()
                        val startedAt = Instant.ofEpochSecond(input.readLong(), input.readInt().toLong())
                        val root = Path.of(input.readUTF())
                        val manifest = input.readUTF()
                        require(pid > 0 && root.isAbsolute && root.normalize() == root && manifest.matches(Regex("[0-9a-f]{64}")))
                        Primary(pid, startedAt, root, manifest)
                    }
                require(input.read() == -1)
                splitFence(nodes, authority)
            }
        }

        private fun readAuthority(input: DataInputStream): BackupAuthority =
            BackupAuthority(Path.of(input.readUTF()), input.readUTF(), input.readUTF())

        private fun readChecksumFile(path: Path): ByteArray {
            require(Files.isRegularFile(path, NOFOLLOW_LINKS))
            val encoded = Files.newInputStream(path).use { it.readNBytes(MAX_SPLIT_FENCE_BYTES + 1) }
            require(encoded.size in (HASH_LENGTH + 1)..MAX_SPLIT_FENCE_BYTES)
            val body = encoded.copyOfRange(0, encoded.size - HASH_LENGTH)
            val digest = String(encoded, body.size, HASH_LENGTH, Charsets.US_ASCII)
            require(RemoteRecoveryFiles.sha256(body) == digest) { "외부 복구 권한 기록이나 프로세스 차단 증거가 손상됐습니다" }
            return body
        }

        private fun splitFence(
            primaries: List<Primary>,
            authority: BackupAuthority,
        ): PrimaryProcessFence {
            require(primaries.map { it.pid }.distinct().size == 2 && primaries.map { it.root }.distinct().size == 2)
            return PrimaryProcessFence(primaries, authority)
        }

        fun capture(processesAndRoots: List<Pair<Process, Path>>): PrimaryProcessFence {
            require(processesAndRoots.size == 3)
            val captured =
                processesAndRoots.map { (process, root) ->
                    require(root.isAbsolute && root.normalize() == root && Files.isDirectory(root, NOFOLLOW_LINKS))
                    val handle = process.toHandle()
                    require(handle.isAlive)
                    require(
                        handle
                            .info()
                            .commandLine()
                            .orElse("")
                            .contains(root.toString()),
                    ) { "primary launch is not bound to its expected root" }
                    Primary(handle.pid(), handle.info().startInstant().orElseThrow(), root)
                }
            require(captured.map { it.pid }.distinct().size == 3 && captured.map { it.root }.distinct().size == 3)
            return PrimaryProcessFence(captured)
        }
    }
}
