package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.promotion.SplitRemoteRecoveryPromotion
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.run.PrimaryProcessFence
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** 원래 거래 호스트에서 프로세스와 볼륨의 차단을 확인한 뒤 교체 기록을 준비한다. */
object SplitRemoteRecoveryPromotionMain {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args.firstOrNull()) {
            "capture" -> {
                require(args.size == 7) { USAGE }
                val evidence = Path.of(args[1])
                val authority = Path.of(args[2])
                val fundsProcess = ProcessHandle.of(args[3].toLong()).orElseThrow()
                val funds = loadSplitRecoverySettings(Path.of(args[4]))
                val matchingProcess = ProcessHandle.of(args[5].toLong()).orElseThrow()
                val matching = loadSplitRecoverySettings(Path.of(args[6]))
                val machine = localMachineSha256()
                val fence = PrimaryProcessFence.captureSplitHandles(listOf(fundsProcess to funds, matchingProcess to matching), authority)
                fence.saveSplit(evidence, machine)
            }

            "prepare" -> {
                require(args.size == 5) { USAGE }
                val fence = PrimaryProcessFence.loadSplit(Path.of(args[1]), localMachineSha256())
                val backup = Path.of(args[2])
                val funds = loadSplitRecoverySettings(Path.of(args[3]))
                val matching = loadSplitRecoverySettings(Path.of(args[4]))
                val cut = SplitRemoteRecoveryFiles.read(backup)
                SplitRemoteRecoveryPromotion.prepare(
                    backup,
                    backup.resolve("funds"),
                    backup.resolve("matching"),
                    cut,
                    funds,
                    matching,
                    fence,
                )
                println("nextAuthorityEpoch=${Math.addExact(cut.authorityEpoch, 1)}")
            }

            else -> {
                error(USAGE)
            }
        }
    }

    private fun localMachineSha256(): String {
        val linuxIdentity = Path.of("/etc/machine-id")
        val machineId =
            if (Files.isRegularFile(linuxIdentity)) {
                require(Files.size(linuxIdentity) in 1..128)
                val identity = Files.readString(linuxIdentity).trim()
                require(identity.matches(Regex("[0-9a-f]{32}")))
                identity
            } else {
                macMachineId()
            }
        return RemoteRecoveryFiles.sha256(machineId.toByteArray(Charsets.US_ASCII))
    }

    private fun macMachineId(): String {
        require(System.getProperty("os.name") == "Mac OS X") { "이 거래 호스트의 기기 ID를 확인할 수 없습니다" }
        val command = ProcessBuilder("/usr/sbin/ioreg", "-rd1", "-c", "IOPlatformExpertDevice").start()
        try {
            require(command.waitFor(5, TimeUnit.SECONDS) && command.exitValue() == 0)
            val line =
                command.inputStream.bufferedReader().useLines { lines ->
                    lines.mapNotNull { MACHINE_UUID_PATTERN.find(it)?.groupValues?.get(1) }.lastOrNull()
                }
            return requireNotNull(line) { "이 Mac의 기기 ID를 확인할 수 없습니다" }
        } finally {
            if (command.isAlive) command.destroyForcibly()
        }
    }

    private val MACHINE_UUID_PATTERN = Regex("\"IOPlatformUUID\" = \"([0-9A-Fa-f-]{36})\"")
    private const val USAGE =
        "capture <fence-path> <external-root> <funds-pid> <funds-source.properties> <matching-pid> <matching-source.properties>\n" +
            "prepare <fence-path> <external-root> <funds-target.properties> <matching-target.properties>"
}
