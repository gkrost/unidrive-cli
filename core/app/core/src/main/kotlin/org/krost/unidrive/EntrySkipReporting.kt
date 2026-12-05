package org.krost.unidrive

/**
 * The provider's own count of listing entries it deliberately leaves out: OneDrive's Personal Vault stub and package
 * entries (a OneNote notebook). The daemon surfaces them in `daemon.status`'s `provider_health.skipped`; a provider
 * without such entries does not implement this and the daemon feature-detects it.
 */
interface EntrySkipReporting {
    /** A reading taken now; never blocks. Counts are per daemon run. */
    fun skippedEntries(): SkippedEntries
}

data class SkippedEntries(
    val vault: Long,
    val packageEntries: Long,
)
