pluginManagement {
    if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
        repositories {
            // CI의 빌드 플러그인 의존성은 Maven Central 미러를 먼저 조회한다.
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
            gradlePluginPortal()
        }
    }
}

rootProject.name = "exchange-core"

include(
    "domain-common",
    "domain-market",
    "domain-market-data",
    "domain-settlement",
    "domain-order",
    "domain-matching",
    "domain-ledger",
    "domain-fee",
    "domain-trading",
    "benchmark-jmh",
    "app-trading-protocol",
    "app-trading-history",
    "app-ledger",
    "app-matching",
    "app-order",
    "app-market",
    "app-ledger-stream",
    "app-trading-query",
    "app-market-data",
    "app-trading-projection",
    "app-trading-engine",
    "app-trading-recovery",
    "app-trading-gateway",
    "app-trading-feed",
    "app-api",
    "architecture-tests",
)
