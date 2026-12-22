plugins {
    kotlin("jvm")
    `java-library`
    kotlin("plugin.spring")
}

dependencies {
    implementation(platform(libs.spring.boot.bom))

    api(project(":domain-common"))
    api(project(":domain-ledger"))

    implementation("org.springframework:spring-jdbc")

    testImplementation("org.junit.jupiter:junit-jupiter-api")

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
