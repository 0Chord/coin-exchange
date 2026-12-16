plugins {
    kotlin("jvm")
    `java-library`
}

dependencies {
    api(platform(libs.spring.boot.bom))

    api(project(":domain-trading"))
    api(project(":app-trading-query"))
    api(project(":app-trading-engine"))
    api(project(":app-trading-recovery"))
    api(project(":app-ledger-stream"))
    api(project(":app-trading-protocol"))

    implementation(project(":domain-market"))
    implementation(project(":domain-common"))
    implementation(project(":domain-ledger"))
    implementation(project(":domain-market-data"))
    implementation(project(":domain-order"))
    implementation(libs.aeron.cluster)
    implementation("org.springframework:spring-tx")
    implementation("org.slf4j:slf4j-api")

    testImplementation("org.junit.jupiter:junit-jupiter-api")
    testImplementation("org.mockito:mockito-core")

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    jvmArgs("--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED")
}
