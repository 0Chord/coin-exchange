plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(platform(libs.spring.boot.bom))

    api(project(":domain-common"))
    api(project(":domain-fee"))
    api(project(":domain-ledger"))
    api(project(":domain-market"))
    api(project(":domain-matching"))
    api(project(":domain-order"))
    api(project(":domain-settlement"))
    api(project(":domain-trading"))
    api(project(":app-trading-protocol"))
    api(project(":app-trading-history"))
    api(project(":app-market"))
    api(libs.aeron.cluster)
    api("io.micrometer:micrometer-core")

    testImplementation("org.junit.jupiter:junit-jupiter")

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin.target.compilations.named("testFixtures") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

tasks.test {
    jvmArgs("--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED")
}
