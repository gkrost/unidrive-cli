package org.krost.unidrive.cli

import org.krost.unidrive.sync.ConfigValueException
import org.krost.unidrive.sync.PresencePolicy
import org.krost.unidrive.sync.RawGeneral
import org.krost.unidrive.sync.RawProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `[general] require_presence` as `daemon run` reads it (gkrost/unidrive-cli#798). `PresenceSettings.of` is the pure
 * step: a value outside the three is a [ConfigValueException] (the exit 78 of `daemon run`), never read as `off`.
 */
class PresenceSettingsTest {
    @Test
    fun `an unset require_presence is off`() {
        assertEquals(PresencePolicy.OFF, PresenceSettings.of(RawGeneral()).policy)
    }

    @Test
    fun `the three values are read`() {
        assertEquals(PresencePolicy.DESTRUCTIVE, PresenceSettings.of(RawGeneral(require_presence = "destructive")).policy)
        assertEquals(PresencePolicy.ADMIN, PresenceSettings.of(RawGeneral(require_presence = "admin")).policy)
        assertEquals(PresencePolicy.OFF, PresenceSettings.of(RawGeneral(require_presence = "off")).policy)
    }

    @Test
    fun `a typo in require_presence is a config error that names the value, not off`() {
        val e = assertFailsWith<ConfigValueException> { PresenceSettings.of(RawGeneral(require_presence = "destructve")) }
        assertTrue("destructve" in e.message.orEmpty() && "require_presence" in e.message.orEmpty(), e.message)
    }

    // #1553: the profile's own `[providers.<name>] require_presence` wins over `[general]`, "off" included (owner
    // decision 2026-12-15); `[general]` is only the default for a profile without its own value.
    @Test
    fun `a profile's own off wins over a destructive general`() {
        val s = PresenceSettings.of(RawGeneral(require_presence = "destructive"), RawProvider(require_presence = "off"), "work")
        assertEquals(PresencePolicy.OFF, s.policy)
    }

    @Test
    fun `a profile's own admin wins over an unset general`() {
        assertEquals(PresencePolicy.ADMIN, PresenceSettings.of(RawGeneral(), RawProvider(require_presence = "admin"), "work").policy)
    }

    @Test
    fun `a profile without its own require_presence inherits general`() {
        assertEquals(PresencePolicy.DESTRUCTIVE, PresenceSettings.of(RawGeneral(require_presence = "destructive"), RawProvider(), "work").policy)
    }

    @Test
    fun `a typo in a profile's require_presence is a config error naming the profile and the value, not general`() {
        val e =
            assertFailsWith<ConfigValueException> {
                PresenceSettings.of(RawGeneral(require_presence = "admin"), RawProvider(require_presence = "of"), "work")
            }
        assertTrue("[providers.work] require_presence" in e.message.orEmpty() && "\"of\"" in e.message.orEmpty(), e.message)
    }
}
