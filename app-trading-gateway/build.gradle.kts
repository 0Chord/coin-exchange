plugins {
    kotlin("jvm")
    `java-library`
}

dependencies {
    api(platform(libs.spring.boot.bom))

    api(project(":domain-common"))
    api(project(":domain-trading"))
    api(project(":app-order"))
    api(project(":app-market"))
    api(project(":app-trading-query"))
    api(project(":app-trading-engine"))
    api(project(":app-trading-recovery"))
    api(project(":app-trading-protocol"))
    api("io.micrometer:micrometer-core")

    implementation(project(":domain-market"))
    implementation(project(":domain-order"))
    implementation(project(":domain-fee"))
    implementation(libs.aeron.cluster)
    implementation("org.slf4j:slf4j-api")

    testImplementation(testFixtures(project(":app-market")))
    testImplementation(testFixtures(project(":app-trading-protocol")))
    testImplementation("org.junit.jupiter:junit-jupiter-api")
    testImplementation("org.mockito:mockito-core")

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    jvmArgs("--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED")
}
