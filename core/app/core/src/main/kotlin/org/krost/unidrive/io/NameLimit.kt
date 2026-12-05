package org.krost.unidrive.io

/**
 * Names the engine builds from a user's name (conflict copy, archived overwrite, keep-both copy) append text to it and
 * can exceed the 255 UTF-16 units of a path component: Explorer hides such a name and every IPC verb on it answers
 * `invalid_path`. The stem is cut so the whole name fits.
 */
public object NameLimit {
    public const val MAX_NAME_UNITS: Int = 255

    /**
     * [stem] cut so that it plus [tailUnits] (what the caller appends) fits in [maxUnits], on a code-point boundary.
     * Empty when the tail alone is over the limit.
     */
    public fun fitStem(
        stem: String,
        tailUnits: Int,
        maxUnits: Int = MAX_NAME_UNITS,
    ): String {
        val room = (maxUnits - tailUnits).coerceAtLeast(0)
        if (stem.length <= room) return stem
        var end = room
        if (end > 0 && Character.isHighSurrogate(stem[end - 1]) && Character.isLowSurrogate(stem[end])) end--
        return stem.substring(0, end)
    }
}
