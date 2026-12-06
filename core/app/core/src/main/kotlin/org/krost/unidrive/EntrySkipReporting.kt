package org.krost.unidrive

/**
 * The provider's own count of listing entries it deliberately leaves out: OneDrive's Personal Vault stub, package
 * entries (a OneNote notebook) and shortcut items that carry their facets only on `remoteItem`. The daemon surfaces them in `daemon.status`'s `provider_health.skipped`; a provider
 * without such entries does not implement this and the daemon feature-detects it.
 */
interface EntrySkipReporting {
    /** A reading taken now; never blocks. Counts are per daemon run. */
    fun skippedEntries(): SkippedEntries
}

data class SkippedEntries(
    val vault: Long,
    val packageEntries: Long,
    /** Shortcuts (items whose facets and size are only on `remoteItem`) left out while shared items are off. */
    val remoteItem: Long = 0,
)
