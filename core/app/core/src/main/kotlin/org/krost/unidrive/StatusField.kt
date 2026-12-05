package org.krost.unidrive

/** A provider-contributed key/value pair that `unidrive status` renders after the shared fields ([CloudProvider.statusFields]). */
data class StatusField(
    /** Field label as shown in status output. */
    val label: String,
    /** Field value, already formatted for display. */
    val value: String,
)
