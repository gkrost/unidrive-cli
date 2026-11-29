package org.krost.unidrive.sync

/**
 * Writes [key] only when its stored value is not [value] already; true when it wrote. The state database runs with
 * `synchronous=FULL`, so a write of what is there costs a disk sync for nothing: the failure streak was written as "0" by every
 * successful poll (gkrost/unidrive-cli#1082).
 */
fun StateDatabase.setSyncStateIfChanged(
    key: String,
    value: String,
): Boolean {
    if (getSyncState(key) == value) return false
    setSyncState(key, value)
    return true
}
