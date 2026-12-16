package com.exchange.core.api.trading.infrastructure.aeron.gateway.access

import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

internal class GatewayTransportResources(
    private val directory: Path,
) {
    /** 연결과 드라이버가 모두 닫힌 뒤에만 임시 파일 삭제 실패를 재접속과 분리할 수 있다. */
    fun release(
        connection: AutoCloseable?,
        driver: AutoCloseable?,
    ) {
        driver.use { connection?.close() }
        try {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        } catch (_: NoSuchFileException) {
            return
        } catch (error: IOException) {
            logger.warn("Aeron 임시 디렉터리를 정리하지 못했습니다: $directory", error)
        } catch (error: UncheckedIOException) {
            logger.warn("Aeron 임시 디렉터리를 정리하지 못했습니다: $directory", error)
        }
    }

    fun failStartup(
        failure: Throwable,
        connection: AutoCloseable?,
        driver: AutoCloseable?,
    ): Nothing {
        try {
            release(connection, driver)
        } catch (cleanup: Throwable) {
            if (failure !== cleanup) failure.addSuppressed(cleanup)
            if (failure is GatewayTransportReleaseFailure) throw failure
            throw GatewayTransportReleaseFailure(failure)
        }
        throw failure
    }

    private companion object {
        val logger = LoggerFactory.getLogger(GatewayTransportResources::class.java)
    }
}
