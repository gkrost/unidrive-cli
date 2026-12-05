package org.krost.unidrive

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ClientVersionTest {
    private fun <T> withProperty(
        value: String?,
        block: () -> T,
    ): T =
        synchronized(ClientVersion) {
            val before = System.getProperty(ClientVersion.PROPERTY)
            try {
                if (value == null) System.clearProperty(ClientVersion.PROPERTY) else System.setProperty(ClientVersion.PROPERTY, value)
                block()
            } finally {
                if (before == null) System.clearProperty(ClientVersion.PROPERTY) else System.setProperty(ClientVersion.PROPERTY, before)
            }
        }

    @Test
    fun `the announced version is the current one`() =
        withProperty(null) {
            ClientVersion.announce("0.0.4+abc1234")
            assertEquals("0.0.4+abc1234", ClientVersion.current())
        }

    @Test
    fun `nothing announced means no version`() =
        withProperty(null) { assertNull(ClientVersion.current()) }

    @Test
    fun `a blank announcement counts as none`() =
        withProperty("  ") { assertNull(ClientVersion.current()) }
}
