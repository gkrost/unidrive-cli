package org.krost.unidrive.onedrive

import org.krost.unidrive.testing.TestScratch
import kotlin.test.Test
import kotlin.test.assertTrue

class OneDrivePushReplacesPollTest {
    // gkrost/unidrive-cli#1082: Graph's socket.io channel carries the hints that let the daemon stretch its poll.
    @Test
    fun `the OneDrive provider lets a connected channel replace the poll`() {
        val provider = OneDriveProvider(OneDriveConfig(tokenPath = TestScratch.directory("od-push-poll-")))
        assertTrue(provider.remoteChangeChannelReplacesPoll())
        provider.close()
    }
}
