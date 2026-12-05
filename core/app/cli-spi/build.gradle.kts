plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(25)
}

// The CLI extension SPI (package org.krost.unidrive.cli.ext): the contract
// extensions implement and :app:cli loads (the `ts` commands are one). Kept
// out of :app:cli so an extension does not depend on the CLI that loads it
// (archive#560). The SPI's signatures expose CloudProvider (:app:core) and
// SyncConfig (:app:sync), so both are api: an extension declares :app:cli-spi alone.
dependencies {
    api(project(":app:core"))
    api(project(":app:sync"))
}

// An extension author declares :app:cli-spi and nothing else (gkrost/unidrive-cli#32, item 2.5). This source set is that
// author: it depends on this module alone, and `check` compiles it, so a signature of the SPI that names a type its
// consumer cannot see stops the build.
val consumer = sourceSets.create("consumer")

dependencies {
    "consumerImplementation"(project(path))
}

tasks.named("check") { dependsOn("compileConsumerKotlin") }
