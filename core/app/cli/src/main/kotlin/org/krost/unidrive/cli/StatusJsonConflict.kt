package org.krost.unidrive.cli

/**
 * `status --json` prints one profile's row. Combined with a mode that renders prose or a table the flag
 * used to be dropped silently, so a script parsing stdout got a box table and exit 0. Refuse instead.
 */
internal fun statusJsonConflict(
    json: Boolean,
    all: Boolean,
    checkAuth: Boolean,
    audit: Boolean,
): String? {
    if (!json) return null
    // --pending --json is the pending-writes report, a JSON form of its own: --pending is no conflict.
    val mode =
        when {
            checkAuth -> "--check-auth"
            audit -> "--audit"
            all -> "--all"
            else -> return null
        }
    return "Error: --json prints the status of one profile and cannot be combined with $mode."
}
