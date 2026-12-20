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
    api(project(":domain-order"))
    api(project(":domain-matching"))
    api(project(":domain-trading"))

    implementation(project(":domain-ledger"))
    implementation(project(":domain-settlement"))
    implementation(project(":app-matching"))
    implementation(project(":app-ledger"))
    implementation("org.springframework:spring-jdbc")

    testImplementation("org.junit.jupiter:junit-jupiter-api")

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
