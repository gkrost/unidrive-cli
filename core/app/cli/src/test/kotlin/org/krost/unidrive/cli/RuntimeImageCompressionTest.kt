package org.krost.unidrive.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #1028 item 9: the runtime image's jlink `--compress` level is a measured choice, not a habit. The
 * 2026-12-08 start-up measurement (scripts/dev/CdsBench.java, three images jlinked from the same
 * command except the level, each with its dumped CDS archive, 15 interleaved samples per pair on 8
 * cores) kept zip-9: zip-6 and no compression measured no start-up gain outside the same-binary
 * control band, and zip-9 is the smallest image. If this test is removed or loosened, the level can
 * drift without the measurement that would justify the new one. Static text check of the build file,
 * the way BuildAndDistAgreeTest pins its files.
 */
class RuntimeImageCompressionTest {
    private fun buildFile(): Path {
        var d: Path? = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (d != null) {
            val candidate = d.resolve("core/app/cli/build.gradle.kts")
            if (Files.exists(candidate)) return candidate
            d = d.parent
        }
        error("core/app/cli/build.gradle.kts not found above ${System.getProperty("user.dir")}")
    }

    @Test
    fun the_runtime_image_jlinks_at_the_compression_level_the_measurement_justified() {
        val levels =
            Regex("""--compress",\s*"([a-z0-9-]+)"""")
                .findAll(Files.readString(buildFile()))
                .map { it.groupValues[1] }
                .toList()
        assertEquals(listOf("zip-9"), levels, "runtimeImage's single jlink --compress level (measured, #1028 item 9)")
    }
}
