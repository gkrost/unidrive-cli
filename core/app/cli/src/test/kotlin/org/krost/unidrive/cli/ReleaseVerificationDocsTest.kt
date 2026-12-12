package org.krost.unidrive.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The release key's fingerprint is printed in two places (the install page of the site and SECURITY.md), both built from this
 * repository, and the test keeps them equal; every entry point to a release points at the verification steps. A static text check of files in the
 * repository, the way BuildAndDistAgreeTest finds them.
 */
class ReleaseVerificationDocsTest {
    private fun repoRoot(): Path {
        var d: Path? = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (d != null) {
            if (Files.exists(d.resolve("dist/install.sh"))) return d
            d = d.parent
        }
        error("dist/install.sh not found above ${System.getProperty("user.dir")}")
    }

    private fun text(relative: String): String = Files.readString(repoRoot().resolve(relative))

    private val installPage = "https://unidrive.krost.org/install/"

    // Groups of four hex digits, spaces between them, as the key prints them: "C114 9DEF ... 6B2F".
    private val fingerprint = Regex("""\b(?:[0-9A-F]{4} ){9}[0-9A-F]{4}\b""")

    private fun fingerprintsIn(relative: String): List<String> = fingerprint.findAll(text(relative)).map { it.value }.toList()

    @Test
    fun the_install_page_and_SECURITY_md_print_the_same_single_fingerprint() {
        val onSite = fingerprintsIn("site/install/index.html").distinct()
        val inRepo = fingerprintsIn("SECURITY.md").distinct()
        assertEquals(1, onSite.size, "the install page prints exactly one fingerprint: $onSite")
        assertEquals(1, inRepo.size, "SECURITY.md prints exactly one fingerprint: $inRepo")
        assertEquals(onSite, inRepo, "the two copies of the release key fingerprint differ")
    }

    @Test
    fun README_SECURITY_and_the_release_notes_point_at_the_verification_steps() {
        for (file in listOf("README.md", "SECURITY.md", ".github/workflows/release.yml")) {
            assertTrue(installPage in text(file), "$file links the install page ($installPage)")
        }
    }

    @Test
    fun README_SECURITY_NOTICE_and_the_release_notes_name_the_product_Universal_Drive() {
        // gkrost/unidrive-cli#1481: the product name in these texts; the command and the asset names stay `unidrive`.
        for (file in listOf("README.md", "SECURITY.md", "NOTICE", ".github/workflows/release.yml")) {
            assertTrue("Universal Drive" in text(file), "$file names Universal Drive")
            assertTrue("UniDrive" !in text(file), "$file no longer says UniDrive")
        }
    }

    @Test
    fun README_and_SECURITY_say_not_to_sign_in_with_a_build_that_does_not_verify() {
        for (file in listOf("README.md", "SECURITY.md")) {
            val normalized = text(file).replace(Regex("""\s+"""), " ")
            assertTrue(
                "do not sign in to cloud accounts with a build you cannot verify" in normalized,
                "$file carries the fork warning",
            )
        }
    }
}
