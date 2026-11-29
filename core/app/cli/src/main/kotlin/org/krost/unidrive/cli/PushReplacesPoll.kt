package org.krost.unidrive.cli

import org.krost.unidrive.CloudProvider
import org.krost.unidrive.RemoteChangeChannelStatus

/**
 * Whether the poller may stretch its poll to the safety interval right now (gkrost/unidrive-cli#1082): the provider trusts its
 * push channel to replace the poll, and the channel is connected this moment. A channel that is connecting, off, or reports
 * nothing leaves the poll at its interval.
 */
internal fun CloudProvider.pushReplacesPoll(): Boolean =
    remoteChangeChannelReplacesPoll() && remoteChangeChannelStatus()?.state == RemoteChangeChannelStatus.State.CONNECTED
