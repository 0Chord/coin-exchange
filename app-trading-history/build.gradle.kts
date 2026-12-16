plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(project(":domain-common"))
    api(project(":domain-market"))
    api(project(":domain-order"))
    api(project(":domain-fee"))
    api(project(":domain-ledger"))
    api(project(":domain-matching"))
    api(project(":domain-trading"))

    implementation(project(":app-trading-protocol"))
    implementation("org.rocksdb:rocksdbjni:10.1.3")

    testFixturesApi(project(":domain-trading"))
    implementation(project(":domain-settlement"))

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
