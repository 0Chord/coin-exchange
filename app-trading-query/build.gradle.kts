plugins {
    kotlin("jvm")
    `java-library`
    kotlin("plugin.spring")
}

dependencies {
    implementation(platform(libs.spring.boot.bom))

    api(project(":domain-common"))
    api(project(":domain-fee"))
    api(project(":domain-market"))
    api(project(":domain-ledger"))
    api(project(":domain-market-data"))
    api(project(":domain-trading"))
    api(project(":domain-order"))
    api(project(":domain-matching"))

    implementation("org.springframework:spring-tx")
    implementation("com.fasterxml.jackson.core:jackson-annotations")

    testImplementation("org.junit.jupiter:junit-jupiter-api")

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
