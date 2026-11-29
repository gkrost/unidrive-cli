package org.krost.unidrive.cli

import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals

/** gkrost/unidrive-cli#1087: every credential check resolved the config dir again (environment lookups, a probe of the disk). */
class ConfigDirResolvedOnceTest {
    private fun main(resolved: MutableList<Path?>) =
        Main().also { m ->
            m.configDirCache.resolve = { override ->
                resolved.add(override)
                Paths.get("/cfg/resolved")
            }
        }

    @Test
    fun `the config dir is resolved once`() {
        val resolved = mutableListOf<Path?>()
        val main = main(resolved)

        repeat(5) { assertEquals(Paths.get("/cfg/resolved"), main.baseConfigDir) }

        assertEquals(1, resolved.size, "resolved $resolved")
    }

    @Test
    fun `a config dir given on the command line is resolved again`() {
        val resolved = mutableListOf<Path?>()
        val main = main(resolved)
        main.baseConfigDir

        main.configDir = "/elsewhere"
        main.baseConfigDir
        main.baseConfigDir

        assertEquals(listOf(null, Paths.get("/elsewhere")), resolved)
    }
}
