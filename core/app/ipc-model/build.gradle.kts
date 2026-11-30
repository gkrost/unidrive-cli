plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

kotlin {
    jvmToolchain(25)
}

// gkrost/unidrive-cli#266: the typed model of the daemon's IPC wire (replies today; events later), kotlinx-serialization data
// classes in place of hand-concatenated JSON. Converted verb by verb; a converted reply serialises byte for byte to its line
// in the golden corpus (:app:cli's src/test/resources/ipc-contract), which the tests here read. Depends on :app:core only,
// for the one NDJSON escaper (checkModuleEdges enforces that).
dependencies {
    implementation(project(":app:core"))
    implementation(libs.kotlinx.serialization.json)

    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnit()
    val corpus = rootProject.layout.projectDirectory.dir("app/cli/src/test/resources/ipc-contract")
    inputs.dir(corpus).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("ipcContractCorpus")
    systemProperty("ipcContractCorpus", corpus.asFile.path)
}
