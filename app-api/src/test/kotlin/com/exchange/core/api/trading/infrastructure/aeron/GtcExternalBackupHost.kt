package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.recovery.backup.SplitRemoteRecoveryWriter
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 별도 호스트의 영속 디스크를 마운트한 실행 환경에서만 실제 외부 프로세스를 시작한다. */
internal class GtcExternalBackupHost private constructor(
    val tradingHost: String,
    private val sshTarget: String,
    private val backupHost: String,
    private val localRoot: Path,
    private val remoteRoot: Path,
    private val javaExecutable: String,
) : AutoCloseable {
    private val distribution = Path.of(checkNotNull(System.getProperty("fundingDistributionDirectory")))
    private val writers = mutableListOf<Writer>()

    init {
        val marker = "mount-check"
        val nonce = UUID.randomUUID().toString()
        Files.writeString(localRoot.resolve(marker), nonce)
        val readMarker = "cat ${quote(remoteRoot.resolve(marker).toString())}"
        val description =
            ssh(
                "test \"\$($readMarker)\" = ${quote(
                    nonce,
                )} && hostname && df -P ${quote(remoteRoot.toString())} && ${quote(javaExecutable)} -version",
            )
        check(description.lineSequence().first().substringBefore('.') != InetAddress.getLocalHost().hostName.substringBefore('.')) {
            "거래 호스트와 백업 호스트 이름이 같습니다"
        }
        println("외부 보존 호스트 확인\n$description")
        // 게스트에서 직접 풀어 Mac 파일 속성이 배포 클래스에 섞이지 않게 한다.
        val uploadLog = localRoot.resolve("runtime-upload.log")
        val log = ProcessBuilder.Redirect.appendTo(uploadLog.toFile())
        val pack = ProcessBuilder("tar", "-C", distribution.toString(), "-cf", "-", "classes", "lib").redirectError(log)
        pack.environment()["COPYFILE_DISABLE"] = "1"
        val unpack =
            ProcessBuilder(command("tar -xf - -C ${quote(remoteRoot.toString())}"))
                .redirectErrorStream(true)
                .redirectOutput(log)
        val upload = ProcessBuilder.startPipeline(listOf(pack, unpack))
        try {
            check(upload.last().waitFor(90, TimeUnit.SECONDS) && upload.all { !it.isAlive && it.exitValue() == 0 }) {
                "외부 보존 JVM 산출물 전송 실패: ${Files.readString(uploadLog).takeLast(3_000)}"
            }
        } finally {
            upload.asReversed().forEach { it.cleanupTradingProcess() }
        }
    }

    fun start(
        name: String,
        cluster: GtcRestartCluster,
        epoch: Long,
    ): Writer {
        val configurationDirectory = Files.createDirectory(localRoot.resolve("$name-config"))
        val remoteConfiguration = remoteRoot.resolve(configurationDirectory.fileName)
        val sourceManifest = Path.of(cluster.nodeEnvironment(TradingServiceRole.FUNDS).getValue("SPLIT_MANIFEST"))
        Files.copy(sourceManifest, configurationDirectory.resolve("manifest.bin"))
        for (role in TradingServiceRole.entries.filter { it != TradingServiceRole.INTEGRATED }) {
            val properties = Properties()
            properties.putAll(cluster.nodeEnvironment(role))
            properties.setProperty("SPLIT_MANIFEST", remoteConfiguration.resolve("manifest.bin").toString())
            val file = configurationDirectory.resolve("${role.name.lowercase()}.properties")
            Files.newOutputStream(file).use { properties.store(it, null) }
        }
        val arguments =
            listOf(
                "env",
                "SPLIT_RECOVERY_MAX_RETAINED_BYTES=${SplitRemoteRecoveryWriter.DEFAULT_MAX_RETAINED_BYTES}",
                "SPLIT_RECOVERY_RESERVE_BYTES=${SplitRemoteRecoveryWriter.DEFAULT_RESERVE_BYTES}",
                javaExecutable,
                "-XX:ActiveProcessorCount=2",
                "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
                "--add-opens=java.base/java.util.zip=ALL-UNNAMED",
                "-cp",
                "${remoteRoot.resolve("classes")}:${remoteRoot.resolve("lib")}/*",
                "com.exchange.core.api.trading.infrastructure.recovery.SplitRemoteRecoveryBackupMain",
                remoteRoot.resolve(name).toString(),
                backupHost,
                cluster.backupPort(TradingServiceRole.FUNDS).toString(),
                cluster.backupPort(TradingServiceRole.MATCHING).toString(),
                epoch.toString(),
                remoteConfiguration.resolve("funds.properties").toString(),
                remoteConfiguration.resolve("matching.properties").toString(),
            )
        val stopName = "$name.stop"
        val start =
            """
            ${arguments.joinToString(" ", transform = ::quote)} &
            child=${'$'}!
            stop_child() {
              kill "${'$'}child" 2>/dev/null || :
              wait "${'$'}child"
              status=${'$'}?
              [ "${'$'}status" -eq 0 ] || [ "${'$'}status" -eq 143 ]
            }
            trap 'stop_child; exit 143' HUP INT TERM
            while kill -0 "${'$'}child" 2>/dev/null && [ ! -f ${quote(remoteRoot.resolve(stopName).toString())} ]; do sleep 0.1; done
            [ -f ${quote(remoteRoot.resolve(stopName).toString())} ] || exit 1
            stop_child
            """.trimIndent()
        val log = localRoot.resolve("$name.log")
        val process = ProcessBuilder(command(start)).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        val writer = Writer(localRoot.resolve(name), localRoot.resolve(stopName), log, process)
        writers.add(writer)
        return writer
    }

    private fun ssh(action: String): String {
        val log = Files.createTempFile("exchange-dr-ssh-", ".log")
        try {
            val process = ProcessBuilder(command(action)).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            try {
                check(process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0) {
                    "별도 백업 호스트 작업 실패: ${Files.readString(log).takeLast(3_000)}"
                }
                return Files.readString(log)
            } finally {
                process.cleanupTradingProcess()
            }
        } finally {
            Files.deleteIfExists(log)
        }
    }

    private fun command(action: String): List<String> = listOf("ssh", "-oBatchMode=yes", "-oConnectTimeout=10", "--", sshTarget, action)

    override fun close() {
        check(localRoot.fileName == remoteRoot.fileName && remoteRoot.fileName.toString().startsWith(TEST_ROOT_PREFIX))
        check(writers.all { it.stopped }) { "외부 보존 JVM 정지를 확인하지 못해 시험 경로를 보존합니다: $localRoot" }
        ssh("rm -rf -- ${quote(remoteRoot.toString())}")
    }

    class Writer(
        val root: Path,
        private val stop: Path,
        private val log: Path,
        private val process: Process,
    ) : AutoCloseable {
        var stopped = false
            private set

        fun checkHealthy() {
            check(process.isAlive) { "외부 보존 JVM 종료\n${output()}" }
        }

        fun output(): String = Files.readString(log).takeLast(6_000)

        override fun close() {
            if (stopped) return
            checkHealthy()
            Files.writeString(stop, "stop")
            try {
                check(process.waitFor(40, TimeUnit.SECONDS) && process.exitValue() == 0) {
                    "외부 보존 JVM 정상 종료 실패\n${output()}"
                }
                stopped = true
            } finally {
                process.cleanupTradingProcess()
            }
        }
    }

    companion object {
        private const val TEST_ROOT_PREFIX = "exchange-split-dr-test-"

        fun fromEnvironment(tradingRoot: Path): GtcExternalBackupHost? {
            val host = System.getenv("EXCHANGE_DR_BACKUP_SSH") ?: return null
            require(host.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*(?:@[A-Za-z0-9_][A-Za-z0-9_.-]*)?")))

            fun required(name: String): String = requireNotNull(System.getenv(name)) { "$name 설정이 필요합니다" }

            val tradingHost = required("EXCHANGE_DR_TRADING_HOST")
            val backupHost = required("EXCHANGE_DR_BACKUP_HOST")
            val tradingAddress = InetAddress.getByName(tradingHost)
            val backupAddress = InetAddress.getByName(backupHost)
            require(!tradingAddress.isLoopbackAddress && !backupAddress.isLoopbackAddress && tradingAddress != backupAddress)
            val mount = Path.of(required("EXCHANGE_DR_BACKUP_MOUNT")).toRealPath()
            require(Files.getFileStore(mount) != Files.getFileStore(tradingRoot)) { "백업 마운트가 거래 로컬 디스크와 같습니다" }
            val remoteMount = Path.of(required("EXCHANGE_DR_BACKUP_REMOTE_ROOT"))
            require(remoteMount.isAbsolute && remoteMount.normalize() == remoteMount)
            val localRoot = Files.createTempDirectory(mount, TEST_ROOT_PREFIX)
            return GtcExternalBackupHost(
                tradingHost,
                host,
                backupHost,
                localRoot,
                remoteMount.resolve(localRoot.fileName),
                System.getenv("EXCHANGE_DR_BACKUP_JAVA") ?: "java",
            )
        }

        private fun quote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
    }
}
