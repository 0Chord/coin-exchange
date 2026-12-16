plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(platform(libs.spring.boot.bom))

    api(project(":domain-trading"))
    api(project(":app-trading-engine"))
    api(libs.aeron.cluster)

    implementation(project(":app-trading-history"))
    implementation(project(":domain-order"))
    implementation(project(":domain-fee"))
    implementation(project(":domain-settlement"))

    testImplementation("org.junit.jupiter:junit-jupiter-api")

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin.target.compilations.named("testFixtures") {
    associateWith(kotlin.target.compilations.getByName("main"))
}
