import java.util.Properties

plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlin.serialization)
    // The flaky-test marker (org.krost.unidrive.testing.Flaky) lives in the test fixtures: every module's tests get
    // it from the root build script, and it stays out of the shipped jar.
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)

    // UD-255: the shared correlation-id Ktor plugin lives here so every
    // HTTP-using provider can install it without a new inter-module dep.
    // ktor-client-core brings slf4j-api transitively for the plugin's DEBUG
    // logging.
    implementation(libs.ktor.client.core)
    // The one HTTP engine of the app, named only in UnidriveHttpClient.kt (gkrost/unidrive-cli#566).
    implementation(libs.ktor.client.okhttp)

    // UD-343: shared `UnidriveJson` singleton lives here too so every
    // provider's wire-format parser can stop building its own Json {}
    // configuration block.
    implementation(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.kotlinx.coroutines.test)

    // The provider conformance suite: the contracts each provider module runs against its own fakes.
    testFixturesImplementation(kotlin("test-junit"))
    testFixturesImplementation(libs.kotlinx.coroutines.core)

    testImplementation(project(":providers:onedrive"))

    // archive#644: the plugin's log lines are asserted through a logback ListAppender.
    testImplementation(libs.logback.classic)
}

tasks.test {
    useJUnit()
}

// #1480: the product names, generated from core/gradle.properties (productName, siteUrl) the way :app:cli generates
// BuildInfo, so a rename edits one line. The file is read directly: a composite build that includes core/ (the Android
// app's) does not load an included build's gradle.properties. The command, the jar and the stored names (FrozenNames)
// never come from here.
val generateProductNames =
    tasks.register("generateProductNames") {
        val outputDir = layout.buildDirectory.dir("generated/src/main/kotlin")
        val propertiesFile = rootProject.layout.projectDirectory.file("gradle.properties")
        inputs.file(propertiesFile)
        outputs.dir(outputDir)
        doLast {
            val props = Properties().apply { propertiesFile.asFile.reader(Charsets.UTF_8).use { load(it) } }
            val values = listOf("productName", "siteUrl").map { props.getProperty(it) ?: error("core/gradle.properties has no $it") }
            require(values.none { v -> v.any { it in "\"\\$" || it.isISOControl() } }) { "productName and siteUrl must be plain text: $values" }
            val dir = outputDir.get().asFile.resolve("org/krost/unidrive")
            dir.mkdirs()
            dir.resolve("ProductNames.kt").writeText(
                """
                |package org.krost.unidrive
                |
                |/** The product names, generated from gradle.properties (#1480). */
                |object ProductNames {
                |    const val PRODUCT_NAME = "${values[0]}"
                |    const val SITE_URL = "${values[1]}"
                |}
                """.trimMargin() + "\n",
            )
        }
    }

sourceSets.main {
    kotlin.srcDir(generateProductNames.map { layout.buildDirectory.dir("generated/src/main/kotlin") })
}

tasks.named("compileKotlin") {
    dependsOn(generateProductNames)
}
