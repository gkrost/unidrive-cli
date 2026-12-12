package org.krost.unidrive

import kotlin.test.Test
import kotlin.test.assertEquals

class ProviderConfigResolverTest {
    @Test
    fun `requireEnv returns value for existing env var`() {
        // PATH is set on every platform we target (Linux, macOS, Windows).
        val result = ProviderConfigResolver.requireEnv("PATH", "Usage: set PATH")
        assertEquals(System.getenv("PATH"), result)
    }
}
