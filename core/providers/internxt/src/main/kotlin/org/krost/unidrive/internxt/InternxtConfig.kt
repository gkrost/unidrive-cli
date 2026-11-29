package org.krost.unidrive.internxt

import org.krost.unidrive.io.defaultTokenPath
import org.krost.unidrive.auth.CredentialProtector
import org.krost.unidrive.auth.CredentialProtectors
import org.krost.unidrive.auth.KeyedCredentialProtector
import java.nio.file.Path

data class InternxtConfig(
    val tokenPath: Path = defaultTokenPath("internxt"),
    val clientName: String = System.getenv("INTERNXT_CLIENT_NAME") ?: CLIENT_NAME,
    val clientVersion: String = System.getenv("INTERNXT_CLIENT_VERSION") ?: CLIENT_VERSION,
    // Optional in Internxt's own SDK and sent only when set. Not sent by default: unidrive
    // has no such token and does not invent one. INTERNXT_DESKTOP_HEADER overrides for testing.
    val desktopHeader: String? = System.getenv("INTERNXT_DESKTOP_HEADER")?.takeIf { it.isNotBlank() },
    val notificationsUrl: String = System.getenv("INTERNXT_NOTIFICATIONS_URL") ?: NOTIFICATIONS_URL,
    val keepOverwritten: Boolean = false,
    // The content is AES-CTR with no MAC: the shard hash the bridge recorded is the only integrity check. A download
    // whose recorded hash is in no shape this client can check (blank, another length, not hex) is refused unless this
    // is set, per profile (`allow_unverified_shard_hash = true`); it is then read without the check and a WARN says so.
    val allowUnverifiedShardHash: Boolean = false,
    // `internxt_strict_names = true`, per profile: a create, upload, move or rename to a name the official Internxt clients
    // would not accept ([InternxtNameRules]) is refused before any request, with the reason `name_incompatible: <rule>`.
    val strictNames: Boolean = false,
    // archive#578: the multipart upload policy, per profile. Files whose ciphertext is at or
    // below [uploadCutoffMb] keep the single PUT; above it they go out in
    // [uploadChunkMb] parts, [uploadConcurrency] at a time. Validated by the factory.
    val uploadConcurrency: Int = DEFAULT_UPLOAD_CONCURRENCY,
    val uploadChunkMb: Int = DEFAULT_UPLOAD_CHUNK_MB,
    val uploadCutoffMb: Int = DEFAULT_UPLOAD_CUTOFF_MB,
    // INTERNXT_NOTIFICATIONS=off (also 0 / false) skips the socket.io wake-signal client;
    // sync then relies on the adaptive poll alone. Anything else, or unset, keeps it on.
    val notificationsEnabled: Boolean = parseNotificationsEnabled(System.getenv("INTERNXT_NOTIFICATIONS")),
    /**
     * The current host's native credential store is the secure default for every auth entrypoint, under the vault-key
     * seal of gkrost/unidrive-cli#797 (a no-op until the vault turns sealing on).
     */
    val credentialProtector: CredentialProtector? = internxtCredentialProtector(),
) {
    companion object {
        internal fun parseNotificationsEnabled(raw: String?): Boolean = raw?.trim()?.lowercase() !in setOf("off", "0", "false")

        const val API_BASE_URL = "https://gateway.internxt.com/drive"
        const val CLIENT_NAME = "unidrive"
        const val CLIENT_VERSION = "0.0.1"
        const val NOTIFICATIONS_URL = "https://notifications.internxt.com"

        // archive#578 defaults and bounds (the issue's item 3): concurrency 1 = today's single
        // stream, 16 = the upper bound; 5 MB is the smallest part the bridge accepts;
        // the cutoff default keeps files at or below 100 MB on the single PUT.
        const val DEFAULT_UPLOAD_CONCURRENCY: Int = 4
        const val MAX_UPLOAD_CONCURRENCY: Int = 16
        const val DEFAULT_UPLOAD_CHUNK_MB: Int = 32
        const val MIN_UPLOAD_CHUNK_MB: Int = 5
        const val DEFAULT_UPLOAD_CUTOFF_MB: Int = 100
        const val MIN_UPLOAD_CUTOFF_MB: Int = 100

        /** The bridge refuses more than 10,000 parts per upload; the chunk size grows to honour that. */
        const val MAX_MULTIPART_PARTS: Int = 10_000

        // Public encryption salt from Internxt's open-source desktop client (not a secret).
        // Used in password hashing during auth. Override via env var for custom deployments.
        val CRYPTO_KEY: String = System.getenv("INTERNXT_CRYPTO_KEY") ?: "6KYQBP847D4ATSFA"

        /** Default page size for /files and /folders pagination (no public maximum documented). */
        const val LISTING_PAGE_SIZE: Int = 999

        /**
         * Page size of the cursor listing of one folder (`GET /folders/v2/content/{uuid}/files|folders`): the
         * server validates `limit` as 50..1000 there (archive#647), so 1000 is the largest the endpoint takes.
         */
        const val FOLDER_CONTENT_CURSOR_PAGE_SIZE: Int = 1000

        /**
         * Page size of the deprecated offset listing of one folder (`GET /folders/content/{uuid}/files|folders`):
         * the server validates `limit` as REQUIRED 1..50 there (archive#647); 999 answers 400.
         */
        const val FOLDER_CONTENT_OFFSET_PAGE_SIZE: Int = 50

        /** Page size of `GET /sharings/folders` and `/sharings/files` (`page` is 0-based; 50 is the server's default). */
        const val SHARINGS_PAGE_SIZE: Int = 50

        const val RESUME_TTL_MS: Long = 7L * 24L * 60L * 60L * 1000L

        const val URL_TTL_MS: Long = 10L * 60L * 1000L

        /**
         * The tombstone GC (the inline pass at the top of each upload) skips sidecars younger
         * than this, counted from the sidecar file's mtime — the only age an unparseable
         * sidecar has. A sidecar being rewritten this moment can briefly fail to read or
         * parse, and the pass must not take that moment as proof of garbage; a malformed
         * sidecar older than the grace period is still discarded.
         */
        const val TOMBSTONE_GC_GRACE_MS: Long = 10L * 60L * 1000L

        /** Minimum gap between two tombstone sweeps (gkrost/unidrive-cli#1079); the first upload after start sweeps. */
        const val TOMBSTONE_GC_INTERVAL_MS: Long = 10L * 60L * 1000L

        /** Page size of the cursor listings `/files/sync` and `/folders/sync`; 1000 is the most they take. */
        const val SYNC_PAGE_SIZE: Int = 1000
    }
}

/** The protector of the mnemonic file (credentials.json): the platform one under the vault-key seal (#797). */
fun internxtCredentialProtector(): CredentialProtector = KeyedCredentialProtector(CredentialProtectors.forCurrentPlatform())
