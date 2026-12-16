plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
    id("com.google.protobuf")
}

val protobufVersion = libs.versions.protobuf.get()

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:$protobufVersion"
    }
}

dependencies {
    api(project(":domain-common"))
    api(project(":domain-market"))
    api(project(":domain-order"))
    api(project(":domain-fee"))
    api(project(":domain-ledger"))
    api(project(":domain-matching"))
    api(project(":domain-trading"))

    api("org.agrona:agrona:2.6.1")
    api(libs.protobuf.java)
    implementation(libs.lz4.java)

    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    jvmArgs("--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED")
}

kotlin.target.compilations.named("testFixtures") {
    associateWith(kotlin.target.compilations.getByName("main"))
}
