package org.krost.unidrive.onedrive

import java.time.Instant

/**
 * The first of [candidates] that is a usable time: parsable, and after the epoch. Graph's `fileSystemInfo` holds
 * 1970-01-01 or 0001-01-01 for a client that never set the time; those, and text that is no date, are skipped.
 */
internal fun usableTime(vararg candidates: String?): Instant? =
    candidates.firstNotNullOfOrNull { text ->
        text?.let { runCatching { Instant.parse(it) }.getOrNull() }?.takeIf { it.isAfter(Instant.EPOCH) }
    }
