package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.identity.BoundedExecutionIdentity
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class BoundedExecutionIdentityTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `split Kotlin and generated Java classes hash identically to the merged deployment jar`() {
        val kotlin = root.resolve("kotlin-main")
        val java = root.resolve("java-main")
        val files =
            mapOf("com/exchange/Adapter.class" to byteArrayOf(1, 2, 3), "com/exchange/generated/Command.class" to byteArrayOf(4, 5, 6))
        for ((name, bytes) in files) {
            val base = if ("generated/" in name) java else kotlin
            val path = base.resolve(name)
            Files.createDirectories(path.parent)
            Files.write(path, bytes)
        }
        val jar = root.resolve("app.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            for ((name, bytes) in files.entries.reversed()) {
                out.putNextEntry(JarEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        val split = BoundedExecutionIdentity.digestComponents(mapOf("app-api" to listOf(kotlin, java)), "same-jdk")
        val merged = BoundedExecutionIdentity.digestComponents(mapOf("app-api" to listOf(jar)), "same-jdk")
        assertEquals(split, merged)
        Files.write(java.resolve("com/exchange/generated/Command.class"), byteArrayOf(4, 5, 7))
        assertNotEquals(split, BoundedExecutionIdentity.digestComponents(mapOf("app-api" to listOf(kotlin, java)), "same-jdk"))
    }

    @Test
    fun `같은 모듈의 클래스가 두 번 들어가면 어느 한쪽을 임의로 택하지 않는다`() {
        val outputs = listOf(root.resolve("first"), root.resolve("second"))
        for (output in outputs) {
            Files.createDirectory(output)
            Files.write(output.resolve("Order.class"), byteArrayOf(1))
        }
        assertFailsWith<IllegalStateException> {
            BoundedExecutionIdentity.digestComponents(mapOf("app-order" to outputs), "same-jdk")
        }
    }

    @Test
    fun `모듈을 열거하는 순서는 지문에 영향이 없지만 실행 코드가 빠지면 거절한다`() {
        val order = Files.createDirectory(root.resolve("order"))
        val market = Files.createDirectory(root.resolve("market"))
        Files.write(order.resolve("Order.class"), byteArrayOf(1))
        val marketClass = Files.write(market.resolve("Market.class"), byteArrayOf(2))
        val components = mapOf("app-order" to listOf(order), "app-market" to listOf(market))
        val first = BoundedExecutionIdentity.digestComponents(components, "same-jdk")
        val reversed = components.toList().reversed().toMap()
        assertEquals(first, BoundedExecutionIdentity.digestComponents(reversed, "same-jdk"))

        Files.delete(marketClass)
        assertFailsWith<IllegalArgumentException> {
            BoundedExecutionIdentity.digestComponents(components, "same-jdk")
        }
    }
}
