package org.krost.unidrive.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1300: doctor's change-channel line, read from the running daemon's `daemon.status`
 * `notifications` member. One named test per invariant; if the say-it test is removed or loosened, a change
 * channel the endpoint stopped silently goes unreported again.
 */
class DoctorChangeChannelCheckTest {
    @Test
    fun `doctor_says_the_change_channel_is_off_after_the_client_stopped`() {
        val check = changeChannelCheck("""{"notifications":{"state":"off","hints":0}}""")

        assertNotNull(check, "an off channel must be said, not stay silent")
        assertEquals("change-channel", check.check)
        assertEquals(DoctorCommand.Severity.OK, check.severity, "the poll is the designed safety net: a line, not a failure")
        assertTrue("off" in check.summary, check.summary)
        assertTrue("walk" in check.summary, check.summary)
    }

    @Test
    fun `doctor_is_silent_while_the_change_channel_runs`() {
        assertEquals(null, changeChannelCheck("""{"notifications":{"state":"connected","hints":7}}"""), "nothing says off while the channel runs")
        assertEquals(null, changeChannelCheck("""{"notifications":{"state":"connecting","hints":1}}"""), "a retried channel is not off")
        assertEquals(null, changeChannelCheck("""{"notifications":{"state":"unsupported"}}"""), "a provider without a channel is not this line's business")
        assertEquals(null, changeChannelCheck(null), "no daemon: nothing to say")
    }
}
