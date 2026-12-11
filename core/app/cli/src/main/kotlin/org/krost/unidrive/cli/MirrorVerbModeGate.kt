package org.krost.unidrive.cli

import org.krost.unidrive.sync.ProfileMode

/**
 * The mode gate of the four verbs that work on a mirror profile's sync root: `pin`, `unpin`, `get` and `free`. Each
 * calls it after its checks on the options and before the profile lock, the provider and any database write.
 */
internal fun Main.requireMirrorProfile(verb: String) {
    requireProfileMode(resolveCurrentProfile(), ProfileMode.MIRROR, verb)
}
