plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
    kotlin("plugin.spring")
}

dependencies {
    api(platform(libs.spring.boot.bom))

    api(project(":app-trading-query"))
    api(project(":app-ledger-stream"))
    api("org.springframework:spring-jdbc")

    implementation(project(":domain-common"))
    implementation(project(":domain-market"))
    implementation(project(":domain-market-data"))
    implementation(project(":domain-order"))
    implementation(project(":domain-ledger"))
    implementation(project(":domain-matching"))
    implementation(project(":domain-trading"))
    implementation(project(":app-trading-protocol"))
    implementation("org.slf4j:slf4j-api")
    implementation("tools.jackson.module:jackson-module-kotlin")

    testImplementation(project(":domain-fee"))
    testImplementation("org.junit.jupiter:junit-jupiter-api")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.flywaydb:flyway-database-postgresql")
    testImplementation("org.springframework:spring-context")

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.postgresql:postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin.target.compilations.named("testFixtures") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

tasks.processTestResources {
    from(rootProject.layout.projectDirectory.dir("app-api/src/main/resources/db/migration")) {
        into("db/migration")
    }
}
