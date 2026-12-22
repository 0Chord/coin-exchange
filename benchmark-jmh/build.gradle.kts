plugins {
    kotlin("jvm")
    id("me.champeau.jmh") version "0.7.3"
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

dependencies {
    implementation(project(":domain-common"))
    implementation(project(":domain-order"))
    implementation(project(":domain-matching"))

    add("jmh", project(":domain-common"))
    add("jmh", project(":domain-ledger"))
    add("jmh", project(":domain-market"))
    add("jmh", project(":domain-settlement"))
    add("jmh", project(":domain-order"))
    add("jmh", project(":domain-matching"))
    add("jmh", project(":domain-trading"))
}

// 빠른 실행 확인용 기본값이다. 운영 성능을 검증하는 설정은 아니다.
// 기록한 측정 결과의 별도 CLI 옵션과 포함·제외 범위는 benchmark-jmh/README.md를 참고한다.
// 벤치마크 클래스의 @Fork, @Warmup, @Measurement에도 같은 짧은 기본값이 있다.
jmh {
    benchmarkMode = listOf("thrpt")
    fork = 1
    warmupIterations = 1
    iterations = 3
    warmup = "500ms"
    timeOnIteration = "500ms"
    timeUnit = "s"
    resultFormat = "JSON"
    jmhVersion = "1.37"
}

// 단일 프로세스 왕복 측정 전용이다. 일반 JMH 실행과 배포 산출물에는 포함하지 않는다.
val policyBench = sourceSets.create("policyBench")
dependencies {
    add(policyBench.implementationConfigurationName, project(":domain-settlement"))
    add(policyBench.implementationConfigurationName, project(":app-trading-protocol"))
    add(policyBench.implementationConfigurationName, project(":app-trading-history"))
}

tasks.register<JavaExec>("policyBench") {
    group = "benchmark"
    classpath = policyBench.runtimeClasspath
    mainClass = "com.exchange.core.benchmark.PolicyRoundTripKt"
    jvmArgs("-Xms512m", "-Xmx512m", "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED")
    args(
        providers.gradleProperty("policyPairs").getOrElse("5000"),
        providers.gradleProperty("policyRounds").getOrElse("6"),
    )
}
