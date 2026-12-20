plugins {
    kotlin("jvm")
    `java-library`
}

dependencies {
    api(platform(libs.spring.boot.bom))

    api(project(":domain-common"))
    api(project(":domain-market-data"))
    api(project(":domain-trading"))
    api(project(":app-trading-query"))
    api("tools.jackson.core:jackson-databind")

    implementation(project(":domain-market"))
    implementation(project(":domain-order"))
    implementation("io.lettuce:lettuce-core")
    implementation("org.slf4j:slf4j-api")
    implementation("org.springframework:spring-tx")

    testImplementation(project(":domain-fee"))
    testImplementation("org.junit.jupiter:junit-jupiter-api")
    testImplementation("org.mockito:mockito-core")
    testImplementation("org.testcontainers:testcontainers")
    testImplementation("tools.jackson.module:jackson-module-kotlin")

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
