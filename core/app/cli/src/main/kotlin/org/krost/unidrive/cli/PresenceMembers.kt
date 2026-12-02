package org.krost.unidrive.cli

import org.krost.unidrive.ipc.PresenceStatus
import org.krost.unidrive.sync.PresenceProofs

/** The two presence members of one `daemon.status` reply. */
internal data class PresenceMembers(
    val capabilities: List<String>,
    val status: PresenceStatus,
)

/**
 * #798: the capability list and the `presence` member from **one** reading of the enrolment. `enrolled` is live (an
 * anchor can land at any time), so two reads can straddle an enrolment and let a client see `enrolled: true` beside a
 * capability list without `user-presence:v1`.
 */
internal fun presenceMembers(
    capabilities: List<String>,
    presence: PresenceProofs,
): PresenceMembers {
    val enrolled = presence.enrolled
    return PresenceMembers(
        capabilities = if (enrolled) capabilities + PresenceProofs.CAPABILITY else capabilities,
        status = PresenceStatus(policy = presence.policy.wire, enrolled = enrolled),
    )
}
