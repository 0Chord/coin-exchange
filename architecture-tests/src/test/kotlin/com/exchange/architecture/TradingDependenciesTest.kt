package com.exchange.architecture

import com.exchange.architecture.rules.TradingDependencies
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import org.junit.jupiter.api.io.TempDir
import java.lang.classfile.ClassFile
import java.lang.classfile.attribute.SourceFileAttribute
import java.lang.constant.ClassDesc
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

class TradingDependenciesTest {
    @TempDir lateinit var root: Path

    @Test fun `자금과 매칭은 같은 전송 계약에 의존할 수 있다`() {
        TradingDependencies.check(
            classes(
                "funding.dispatch.Sender" to "protocol.dispatch.Order",
                "matching.Receiver" to "protocol.dispatch.Order",
                "protocol.result.Fill" to "protocol.dispatch.Order",
            ),
        )
    }

    @Test fun `자금 하위 패키지도 매칭을 직접 참조할 수 없다`() {
        rejects("funding.state.Session" to "matching.Engine")
    }

    @Test fun `매칭이 자금 하위 패키지를 직접 참조하면 거절한다`() {
        rejects("matching.Engine" to "funding.ledger.Entry")
    }

    @Test fun `파일이 순환하지 않아도 같은 영역 안의 두 하위 패키지가 서로 의존하면 거절한다`() {
        rejects(
            "protocol.dispatch.Order" to "protocol.result.Fill",
            "protocol.result.Receipt" to "protocol.dispatch.Token",
        )
    }

    @Test fun `서로 다른 하위 패키지를 통한 상위 영역의 순환도 거절한다`() {
        rejects(
            "funding.dispatch.Sender" to "protocol.dispatch.Order",
            "protocol.result.Receipt" to "funding.state.Session",
        )
    }

    @Test fun `같은 하위 패키지 안에서 두 파일이 서로 의존하면 거절한다`() {
        rejects(
            "funding.ledger.Entry" to "funding.ledger.Book",
            "funding.ledger.Book" to "funding.ledger.Entry",
        )
    }

    @Test fun `하나의 Kotlin 파일 안에서 두 타입이 서로 참조할 수 있다`() {
        val entry = "funding.ledger.Entry"
        val book = "funding.ledger.Book"
        TradingDependencies.check(
            classes(entry to book, book to entry, sources = mapOf(entry to "Ledger.kt", book to "Ledger.kt")),
        )
    }

    @Test fun `클래스 사이에 순환이 없어도 Kotlin 파일 사이의 순환은 거절한다`() {
        val entry = "funding.ledger.Entry"
        val book = "funding.ledger.Book"
        val receipt = "funding.ledger.Receipt"
        val types =
            classes(
                entry to book,
                book to receipt,
                sources = mapOf(entry to "Entry.kt", receipt to "Entry.kt", book to "Book.kt"),
            )
        val error = assertFailsWith<AssertionError> { TradingDependencies.check(types) }
        assertContains(error.message.orEmpty(), "Entry.kt")
        assertContains(error.message.orEmpty(), "Book.kt")
    }

    private fun rejects(vararg references: Pair<String, String>) {
        val types = classes(*references)
        val error = assertFailsWith<AssertionError> { TradingDependencies.check(types) }
        for ((origin, target) in references) {
            assertContains(error.message.orEmpty(), origin)
            assertContains(error.message.orEmpty(), target)
        }
    }

    private fun classes(
        vararg references: Pair<String, String>,
        sources: Map<String, String> = emptyMap(),
    ): JavaClasses {
        val targets = references.toMap()
        for (name in targets.keys + targets.values) {
            val bytes =
                ClassFile.of().build(ClassDesc.of("com.exchange.core.trading.$name")) { builder ->
                    sources[name]?.let { builder.with(SourceFileAttribute.of(it)) }
                    val target = targets[name]
                    if (target != null) builder.withField("reference", ClassDesc.of("com.exchange.core.trading.$target"), 0)
                }
            Files.write(root.resolve("$name.class"), bytes)
        }
        return ClassFileImporter().importPath(root)
    }
}
