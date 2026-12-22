package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.recovery.backup.RemoteAeronBackup
import com.exchange.core.api.trading.infrastructure.recovery.backup.RemoteAeronBackupSettings
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 독립된 네 번째 프로세스의 진입점이다. primary를 시작하거나 기존 recording을 삭제하지 않는다. */
object RemoteAeronBackupMain {
    @JvmStatic fun main(args: Array<String>) {
        val options =
            args.toList().chunked(2).associate {
                require(it.size == 2 && it[0].startsWith("--"))
                it[0] to it[1]
            }
        val root = Path.of(requireNotNull(options["--run-root"]))
        val manifest = BoundedTradingStateCodec().decodeManifest(Files.readAllBytes(Path.of(requireNotNull(options["--manifest"]))))
        val settings =
            RemoteAeronBackupSettings(
                root,
                manifest,
                requireNotNull(options["--consensus-endpoints"]),
                options["--host"] ?: "127.0.0.1",
                options["--base-port"]?.toInt() ?: 26_000,
                options["--cluster-id"]?.toInt() ?: 97,
                options["--authority-epoch"]?.toLong() ?: 1,
            )
        RemoteAeronBackup.launch(settings).use { backup ->
            val signal = CountDownLatch(1)
            Runtime.getRuntime().addShutdownHook(Thread { signal.countDown() })
            println("BACKUP_STARTED root=$root authority=${settings.authorityEpoch}")
            var published = -1L
            while (!signal.await(100, TimeUnit.MILLISECONDS)) {
                backup.checkHealthy()
                backup.certificate?.let {
                    if (it.recoverableThrough >
                        published
                    ) {
                        published = it.recoverableThrough
                        println("REMOTE_PROTECTED through=$published proof=${it.recoveryManifestSha256}")
                    }
                }
            }
        }
    }
}
