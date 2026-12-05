package org.krost.unidrive

import java.nio.file.Path

/**
 * SPI for provider discovery via [java.util.ServiceLoader]; each provider module declares its implementation in
 * `META-INF/services/org.krost.unidrive.ProviderFactory`.
 */
@Suppress("TooManyFunctions") // one SPI: each provider-lifecycle hook (create, auth, preflight) is a separate optional default
interface ProviderFactory {
    /** Provider type identifier (e.g. "sftp", "onedrive"). */
    val id: String

    /** Display metadata for the provider (id, displayName, tier, etc.). */
    val metadata: ProviderMetadata

    /**
     * Creates a [CloudProvider] from pre-resolved configuration.
     *
     * @param properties the `config.toml` field names (`host`, `port`, `client_id`, ...); the caller has
     *   already resolved config-file-versus-env-var precedence.
     * @param tokenPath directory where this profile stores tokens/credentials.
     * @throws ConfigurationException if required properties are missing or invalid.
     */
    fun create(
        properties: Map<String, String?>,
        tokenPath: Path,
    ): CloudProvider

    /** Whether this provider has enough configuration to count as authenticated; [properties] as in [create]. */
    fun isAuthenticated(
        properties: Map<String, String?>,
        profileDir: Path,
    ): Boolean

    /** Offline credential health check (token files, env vars, config completeness); no network calls. Defaults to [isAuthenticated]. */
    fun checkCredentialHealth(
        properties: Map<String, String?>,
        profileDir: Path,
    ): CredentialHealth =
        if (isAuthenticated(properties, profileDir)) {
            CredentialHealth.Ok
        } else {
            CredentialHealth.Missing("Not configured or missing credentials")
        }

    /** Whether a file of this provider in [profileDir] is sealed under the vault's credential seal key, so the profile stays locked until `vault.unlock`. */
    fun needsCredentialSeal(profileDir: Path): Boolean = false

    /**
     * Rewrites this provider's credential files in [profileDir] (token, credentials, pending sign-in) under the
     * seal policy `vault seal-credentials on|off` installed in this process. Default: no such files.
     */
    fun migrateCredentialFiles(profileDir: Path): org.krost.unidrive.auth.CredentialMigrationResult =
        org.krost.unidrive.auth.CredentialMigrationResult()

    /** One line naming the connection target for `--verbose` (bucket, host:port, remote name), with secrets masked. */
    fun describeConnection(
        properties: Map<String, String?>,
        profileDir: Path,
    ): String = "$id provider"

    /** The provider-specific prompts of the `profile add` wizard, issued in list order (a dependent prompt goes after the one it depends on). */
    fun credentialPrompts(): List<PromptSpec> = emptyList()

    /**
     * Checks the non-secret values `profile add` was given before the profile is written, without
     * side effects (nothing is created). Returns the refusal, or null when the values are usable.
     * Default: nothing to check.
     */
    fun preflightAdd(properties: Map<String, String?>): AddRefusal? = null

    /** Environment-variable name to config-property key, for credentials this provider reads from the environment. The CLI warns when both the variable and the `config.toml` key are set (env is then ignored). */
    fun envVarMappings(): Map<String, String> = emptyMap()

    /** Whether this provider has an interactive auth flow (typically OAuth) for the CLI `auth` subcommand and the MCP `auth_begin` / `auth_complete` tools. */
    fun supportsInteractiveAuth(): Boolean = false

    /** Begins an interactive auth flow; only invoked when [supportsInteractiveAuth] is true. */
    suspend fun beginInteractiveAuth(profileDir: java.nio.file.Path): BeginAuthResult =
        throw UnsupportedOperationException("$id has no interactive auth flow")

    /** Resumes an interactive auth flow with the handle from [beginInteractiveAuth]. */
    suspend fun completeInteractiveAuth(
        profileDir: java.nio.file.Path,
        continuationHandle: String,
        // A one-time secret the completion needs (Dropbox's pasted authorization code); never a command-line argument.
        secret: String? = null,
    ): CompleteAuthResult =
        throw UnsupportedOperationException("$id has no interactive auth flow")

    /**
     * [beginInteractiveAuth] with the profile's non-secret config [properties] (the keys [create] gets,
     * without passwords and secrets), for a flow that needs a profile value before any token exists:
     * Dropbox's app key. Defaults to the variant without them.
     */
    suspend fun beginInteractiveAuth(
        profileDir: java.nio.file.Path,
        properties: Map<String, String?>,
    ): BeginAuthResult = beginInteractiveAuth(profileDir)

    /** [completeInteractiveAuth] with the profile's non-secret config, as the begin above. */
    suspend fun completeInteractiveAuth(
        profileDir: java.nio.file.Path,
        continuationHandle: String,
        secret: String?,
        properties: Map<String, String?>,
    ): CompleteAuthResult = completeInteractiveAuth(profileDir, continuationHandle, secret)

    /** Abandons an in-flight interactive auth flow, releasing per-handle resources (HTTP clients, timers). Default no-op. */
    suspend fun cancelInteractiveAuth(continuationHandle: String) { /* no-op */ }
}

/** A stable [token] a front-end switches on and a human [message] (never a secret). */
data class AddRefusal(
    val token: String,
    val message: String,
)

/** Offline credential health diagnostic (no network calls). */
sealed class CredentialHealth {
    object Ok : CredentialHealth()

    data class Warning(
        val message: String,
    ) : CredentialHealth()

    data class Missing(
        val message: String,
        /** The check could not reach the credential store and may succeed later (a locked keyring). */
        val retryable: Boolean = false,
    ) : CredentialHealth()

    /**
     * The credential stops working soon. [hours] is the whole hours left (0 = expired already, or under an hour left);
     * [remainingMs], when the provider knows it, is the exact time left and tells the two apart: positive = still valid,
     * zero or negative = expired. Null = only [hours] is known (a 0 then means expired).
     */
    data class ExpiresIn(
        val hours: Long,
        val message: String,
        val remainingMs: Long? = null,
    ) : CredentialHealth()
}
