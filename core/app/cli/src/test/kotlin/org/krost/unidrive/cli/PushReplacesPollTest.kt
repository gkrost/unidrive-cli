package org.krost.unidrive.cli

import org.krost.unidrive.CloudProvider
import org.krost.unidrive.RemoteChangeChannelStatus
import org.krost.unidrive.RemoteChangeChannelStatus.State
import org.krost.unidrive.sync.FakeCloudProvider
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PushReplacesPollTest {
    private fun provider(
        trusted: Boolean,
        status: RemoteChangeChannelStatus?,
    ): CloudProvider =
        object : CloudProvider by FakeCloudProvider() {
            override fun remoteChangeChannelReplacesPoll() = trusted

            override fun remoteChangeChannelStatus() = status
        }

    @Test
    fun `a connected channel of a provider that trusts it replaces the poll`() {
        assertTrue(provider(trusted = true, RemoteChangeChannelStatus(State.CONNECTED)).pushReplacesPoll())
    }

    @Test
    fun `a channel that is connecting or off does not replace the poll`() {
        assertFalse(provider(trusted = true, RemoteChangeChannelStatus(State.CONNECTING)).pushReplacesPoll())
        assertFalse(provider(trusted = true, RemoteChangeChannelStatus(State.OFF)).pushReplacesPoll())
        assertFalse(provider(trusted = true, status = null).pushReplacesPoll())
    }

    @Test
    fun `a connected channel the provider does not trust leaves the poll alone`() {
        assertFalse(provider(trusted = false, RemoteChangeChannelStatus(State.CONNECTED)).pushReplacesPoll())
    }
}
