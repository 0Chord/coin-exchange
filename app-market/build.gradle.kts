plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

tasks.named<ProcessResources>("processTestFixturesResources") {
    from(rootProject.layout.projectDirectory.file("engineering/examples/krw-markets.json"))
    from(rootProject.layout.projectDirectory.file("engineering/examples/krw-v1.json"))
}

dependencies {
    implementation(platform(libs.spring.boot.bom))

    api(project(":domain-common"))
    api(project(":domain-fee"))
    api(project(":domain-market"))
    api(project(":domain-trading"))
    implementation(project(":domain-order"))

    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.junit.jupiter:junit-jupiter-api")

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
