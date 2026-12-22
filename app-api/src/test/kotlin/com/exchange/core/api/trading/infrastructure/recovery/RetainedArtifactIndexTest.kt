package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.api.trading.infrastructure.recovery.bundle.RetainedArtifact
import com.exchange.core.api.trading.infrastructure.recovery.bundle.RetainedArtifactIndex
import com.exchange.core.api.trading.infrastructure.recovery.bundle.RetainedExecutionBundle
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RetainedArtifactIndexTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `복구 인덱스는 기존 파일 형식과 실행 클래스패스 순서를 유지한다`() {
        val path = listOf("artifacts/0", "artifacts/1/lib.jar")
        val artifact = RetainedArtifact("artifacts/0/Node.class", 123L, "a".repeat(64))
        val library = RetainedArtifact("artifacts/1/lib.jar", 456L, "b".repeat(64))
        val bytes = RetainedArtifactIndex(path, listOf(artifact, library)).encode("e".repeat(64), "f".repeat(64))
        Files.write(root.resolve("artifact-index.bin"), bytes)

        val expected = path.joinToString(File.pathSeparator) { root.resolve(it).toString() }
        assertEquals(expected, RetainedExecutionBundle.classPath(root))
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            assertEquals(0x52414232, input.readInt())
            assertEquals("e".repeat(64), input.readUTF())
            assertEquals("f".repeat(64), input.readUTF())
            assertEquals(2, input.readInt())
            assertEquals(path[0], input.readUTF())
            assertEquals(path[1], input.readUTF())
            assertEquals(2, input.readInt())
            assertEquals("artifacts/0/Node.class", input.readUTF())
            assertEquals(123L, input.readLong())
            assertEquals("a".repeat(64), input.readUTF())
            assertEquals("artifacts/1/lib.jar", input.readUTF())
            assertEquals(456L, input.readLong())
            assertEquals("b".repeat(64), input.readUTF())
            assertEquals(-1, input.read())
        }
    }

    @Test
    fun `복구 루트 밖을 가리키는 클래스패스는 거부한다`() {
        val bytes = RetainedArtifactIndex(listOf("../outside.jar"), emptyList()).encode("e".repeat(64), "f".repeat(64))
        Files.write(root.resolve("artifact-index.bin"), bytes)
        assertFailsWith<IllegalArgumentException> { RetainedExecutionBundle.classPath(root) }
    }
}
