plugins {
    kotlin("jvm")
    `java-library`
}

dependencies {
    implementation(platform(libs.spring.boot.bom))

    api(project(":domain-trading"))
    implementation("org.apache.kafka:kafka-clients")

    implementation(project(":app-trading-protocol"))
    implementation("org.slf4j:slf4j-api")

    testImplementation("org.junit.jupiter:junit-jupiter-api")

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
