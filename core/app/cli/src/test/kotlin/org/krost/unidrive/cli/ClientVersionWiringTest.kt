package org.krost.unidrive.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

/** `main` must tell the provider modules which build is running; they cannot see `BuildInfo` themselves. */
class ClientVersionWiringTest {
    @Test
    fun main_announces_the_version_of_the_build() {
        var d: Path? = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (d != null && !Files.exists(d.resolve("app/cli/src/main/kotlin/org/krost/unidrive/cli/Main.kt"))) d = d.parent
        val main = Files.readString(requireNotNull(d) { "Main.kt not found" }.resolve("app/cli/src/main/kotlin/org/krost/unidrive/cli/Main.kt"))
        assertTrue("ClientVersion.announce(BuildInfo.versionString())" in main, "Main.kt announces BuildInfo.versionString()")
    }
}
