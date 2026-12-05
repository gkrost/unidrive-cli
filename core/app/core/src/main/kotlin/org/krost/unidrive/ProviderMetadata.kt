package org.krost.unidrive

import java.util.ServiceLoader

data class ProviderMetadata(
    val id: String,
    val displayName: String,
    val description: String,
    val authType: String,
    val encryption: String,
    val jurisdiction: String,
    val gdprCompliant: Boolean,
    val cloudActExposure: Boolean,
    val signupUrl: String?,
    val tier: String,
    val userRating: Double? = null,
    val benchmarkGrade: String? = null,
    val affiliateUrl: String? = null,
    /** Maximum concurrent in-flight transfers the sync pass issues against this provider. 4 is the conservative default for un-audited providers. */
    val maxConcurrentTransfers: Int = 4,
    /**
     * How many hydration downloads of SMALL files (below 1 MiB) the daemon runs at once, and the
     * `transfer_budget` it reports in `daemon.status`. Small files are latency-bound, so more in flight brings
     * a folder of them down faster; large files run at [maxConcurrentLargeDownloads]. Uploads are not
     * affected: they share [maxConcurrentTransfers] with the sync pass.
     */
    val maxConcurrentSmallDownloads: Int = maxConcurrentTransfers,
    /**
     * How many hydration downloads of LARGE files (1 MiB or more, or of unknown size) the daemon runs at once.
     * Separate from [maxConcurrentTransfers] because that cap can exist for uploads alone (Internxt's IV-pinning
     * upload race). While the provider throttles, every download falls back to [maxConcurrentTransfers]
     * (see the engine's DownloadBudget).
     */
    val maxConcurrentLargeDownloads: Int = maxConcurrentTransfers,
    /**
     * Whether the provider's `quota()` reports the ACCOUNT's storage plan. `daemon.status` carries the `quota`
     * snapshot only for such providers; localfs, whose quota() probes the machine's FileStore, declares false
     * so the field is absent rather than mislabelled.
     */
    val hasQuota: Boolean = true,
    /**
     * Minimum spacing (ms) between two back-to-back request starts: 0 without a documented pacing requirement,
     * > 0 for endpoints throttled by rate rather than concurrency (Graph 200 ms). Not carried across engine runs.
     */
    val minRequestSpacingMs: Long = 0L,
    /** Home-directory name of the default sync root; null means the title-cased provider id ("sftp" gives ~/Sftp). Set only where that differs, as OneDrive's ~/OneDrive. */
    val syncRootDirName: String? = null,
)

object ProviderRegistry {
    private val loader: ServiceLoader<ProviderFactory> = ServiceLoader.load(ProviderFactory::class.java)

    val knownTypes: Set<String> by lazy {
        val discovered = loader.toList().map { it.id }.toSet()
        if (discovered.isEmpty()) {
            error("No ProviderFactory implementations found via ServiceLoader — providers/ JARs missing from classpath?")
        }
        discovered
    }

    fun get(id: String): ProviderFactory? = loader.toList().find { it.id == id }

    fun getMetadata(id: String): ProviderMetadata? = get(id)?.metadata

    /** Trims and lower-cases a user-supplied provider id; null when empty or not a known provider. */
    fun resolveId(raw: String): String? {
        val normalised = raw.trim().lowercase()
        if (normalised.isEmpty()) return null
        return if (normalised in knownTypes) normalised else null
    }

    fun all(): List<ProviderFactory> = loader.toList()

    fun allMetadata(): List<ProviderMetadata> = loader.toList().map { it.metadata }

    /**
     * Sorts [metadata] by [TIER_ORDER]. An unrecognised tier sorts first (`indexOf` is -1), which surfaces the
     * configuration error in the CLI provider table. The parameter lets `ProviderMetadataTest` sort fixtures,
     * since `:app:core`'s test classpath loads no real providers.
     */
    fun allByTier(metadata: List<ProviderMetadata> = allMetadata()): List<ProviderMetadata> =
        metadata.sortedBy { TIER_ORDER.indexOf(it.tier) }

    val TIER_ORDER: List<String> = listOf("Local", "DE-hosted", "EU-hosted", "Self-hosted", "Global")

    fun isKnown(type: String): Boolean = type in knownTypes

    /**
     * The provider to use when no profile is pinned: `"localfs"` when discovered (no setup, never fails auth),
     * else the first discovered provider, else the literal `"localfs"` (the test classpath; `resolveProfile()`
     * then reports a readable error if it is unusable).
     */
    fun defaultProvider(): String {
        val discovered = loader.toList().map { it.id }
        return when {
            "localfs" in discovered -> "localfs"
            discovered.isNotEmpty() -> discovered.first()
            else -> "localfs"
        }
    }
}
