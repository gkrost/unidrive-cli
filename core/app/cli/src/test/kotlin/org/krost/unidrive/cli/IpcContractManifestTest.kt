package org.krost.unidrive.cli

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `ipc-contract/MANIFEST.sha256` pins every corpus fixture by SHA-256 so a consumer that vendors the corpus
 * (see `ipc-contract/README.md`) can detect drift. If this test is removed or loosened, a fixture can change
 * without the consumers' checksum check seeing a new manifest.
 */
class IpcContractManifestTest {
    private val corpusDir: Path =
        Paths.get(checkNotNull(javaClass.getResource("/ipc-contract/MANIFEST.sha256")) { "ipc-contract/MANIFEST.sha256 is missing" }.toURI()).parent

    private fun sha256(file: Path): String =
        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).joinToString("") { "%02x".format(it) }

    private fun manifestLines(): List<Pair<String, String>> =
        Files.readAllLines(corpusDir.resolve("MANIFEST.sha256")).filter { it.isNotBlank() }.map { line ->
            val (hash, path) = line.split("  ", limit = 2).also { check(it.size == 2) { "malformed manifest line: $line" } }
            path to hash
        }

    private fun fixtures(): List<String> =
        Files.walk(corpusDir).use { s ->
            s.filter { Files.isRegularFile(it) }
                .map { corpusDir.relativize(it).joinToString("/") }
                .filter { it != "MANIFEST.sha256" && it != "README.md" }
                .sorted()
                .toList()
        }

    @Test
    fun `manifest lists exactly the fixtures of the corpus`() {
        assertEquals(fixtures(), manifestLines().map { it.first }, "fixture added or removed: regenerate MANIFEST.sha256 (see ipc-contract/README.md)")
    }

    @Test
    fun `every fixture matches its manifest checksum`() {
        val drifted = manifestLines().filter { (path, hash) -> !Files.isRegularFile(corpusDir.resolve(path)) || sha256(corpusDir.resolve(path)) != hash }.map { it.first }
        assertEquals(emptyList(), drifted, "fixture changed without MANIFEST.sha256: regenerate it (see ipc-contract/README.md)")
    }
}
