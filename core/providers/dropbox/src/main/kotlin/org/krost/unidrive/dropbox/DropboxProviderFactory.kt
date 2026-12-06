package org.krost.unidrive.dropbox

import org.krost.unidrive.BeginAuthResult
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.CompleteAuthResult
import org.krost.unidrive.ConfigurationException
import org.krost.unidrive.CredentialHealth
import org.krost.unidrive.PromptSpec
import org.krost.unidrive.ProviderFactory
import org.krost.unidrive.ProviderMetadata
import org.krost.unidrive.auth.maskSecret
import java.nio.file.Files
import java.nio.file.Path

/**
 * [credentialProtector] keeps token.json (and the pending sign-in) protected at rest, as OneDriveProviderFactory does
 * for OneDrive: the host's native store where every host has one (Windows DPAPI, the macOS Keychain); on Linux it is
 * none, the owner-only file (see [org.krost.unidrive.auth.CredentialProtectors.atRestDefaultOrNull]). A token file
 * written before is read as it is and rewritten protected the first time it is loaded. Over either sits the vault-key seal
 * (gkrost/unidrive-cli#797, [org.krost.unidrive.auth.CredentialProtectors.sealableAtRestDefault]), which changes nothing
 * until `vault seal-credentials on`.
 */
@Suppress("TooManyFunctions") // the interface's bare + properties overload pairs and its credential hooks; none of them hides another
open class DropboxProviderFactory(
    private val credentialProtector: org.krost.unidrive.auth.CredentialProtector? =
        org.krost.unidrive.auth.CredentialProtectors.sealableAtRestDefault(),
) : ProviderFactory {
    override val id = "dropbox"

    override val metadata =
        ProviderMetadata(
            id = "dropbox",
            displayName = "Dropbox",
            description = "Dropbox personal and team cloud storage",
            authType = "OAuth2 (browser, PKCE)",
            encryption = "Server-side (Dropbox-managed keys)",
            jurisdiction = "USA",
            gdprCompliant = true,
            cloudActExposure = true,
            signupUrl = null,
            tier = "Global",
            maxConcurrentTransfers = 4,
        )

    override fun create(
        properties: Map<String, String?>,
        tokenPath: Path,
    ): CloudProvider = DropboxProvider(
            DropboxConfig(
                appKey = appKey(properties),
                tokenPath = tokenPath,
                oauthRedirectHost = DropboxConfig.resolveRedirectHost(properties[DropboxConfig.REDIRECT_HOST_KEY]),
                credentialProtector = credentialProtector,
            ),
        )

    private fun appKey(properties: Map<String, String?>): String =
        properties["client_id"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: System.getenv(DropboxConfig.CLIENT_ID_ENV)?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ConfigurationException(
                id,
                "client_id is missing: register a Dropbox app (scoped access, PKCE) with the redirect URI " +
                    "http://${DropboxConfig.DEFAULT_REDIRECT_HOST}:${DropboxConfig.DEFAULT_OAUTH_CALLBACK_PORT}/callback and put its app key in the profile as client_id, " +
                    "(an app registered with http://localhost:... needs oauth_redirect_host = localhost), or set ${DropboxConfig.CLIENT_ID_ENV}",
            )

    override fun isAuthenticated(
        properties: Map<String, String?>,
        profileDir: Path,
    ): Boolean = Files.exists(profileDir.resolve(DropboxAuth.TOKEN_FILE))

    // gkrost/unidrive-cli#797: a token.json sealed under the vault key keeps the profile locked until vault.unlock.
    override fun needsCredentialSeal(profileDir: Path): Boolean =
        org.krost.unidrive.auth.KeyedCredentialProtector.isSealed(profileDir.resolve(DropboxAuth.TOKEN_FILE))

    override fun migrateCredentialFiles(profileDir: Path) =
        org.krost.unidrive.auth.CredentialFileMigration.migrate(profileDir, listOf(DropboxAuth.TOKEN_FILE, PENDING_FLOW_FILE), credentialProtector)

    // archive#866: the no-redirect code flow. `auth begin` hands out the authorize url and keeps the PKCE
    // verifier as a pending flow in the profile folder; `auth complete --code-stdin` exchanges the
    // code the user pasted. Dropbox has no device-code flow, so there is nothing to poll: one call.

    // The app key comes from the profile's client_id first, then the environment: the lookup `create` uses. The
    // sign-in client carries the API client's timeouts, and the caller runs it in a `use` block: one client per
    // sign-in process, closed when it is done.
    internal open fun newHttpClientForBegin(): io.ktor.client.HttpClient =
        dropboxHttpClient(org.krost.unidrive.http.RequestMetricsTap(), DropboxConfig.DEFAULT_USER_AGENT)

    override fun supportsInteractiveAuth(): Boolean = true

    override suspend fun beginInteractiveAuth(profileDir: Path): BeginAuthResult = beginInteractiveAuth(profileDir, emptyMap())

    override suspend fun beginInteractiveAuth(
        profileDir: Path,
        properties: Map<String, String?>,
    ): BeginAuthResult {
        val appKey = appKey(properties)
        val verifier = org.krost.unidrive.auth.Pkce.generateVerifier()
        val state = java.util.UUID.randomUUID().toString()
        val handle = "dropbox-" + java.util.UUID.randomUUID()
        val expiresAt = java.time.Instant.now().plus(java.time.Duration.ofMinutes(10))
        val flow = PendingDropboxFlow(handle, verifier, expiresAt.toString())
        // The save must succeed: no pending flow means no later process can complete the sign-in,
        // so an IOException here stops the handle from being handed out (it propagates).
        // A new flow replaces a pending one, even one sealed under a key this process lacks (#797).
        pendingFlowStore(profileDir).saveReplacingSealed(flow)
        val authorizeUrl =
            newHttpClientForBegin().use { client ->
                DropboxAuth(
                    DropboxConfig(appKey = appKey, tokenPath = profileDir, credentialProtector = credentialProtector),
                    client,
                ).authorizationUrl(state, org.krost.unidrive.auth.Pkce.generateChallenge(verifier), redirect = false)
            }
        return BeginAuthResult.of(
            continuationHandle = handle,
            fields =
                linkedMapOf(
                    "authorize_url" to kotlinx.serialization.json.JsonPrimitive(authorizeUrl),
                    "expires_in" to kotlinx.serialization.json.JsonPrimitive(600),
                    "message" to kotlinx.serialization.json.JsonPrimitive(
                        "Open the url, allow the app, and paste the shown code with: auth complete --handle $handle --code-stdin",
                    ),
                ),
            expiresAt = expiresAt,
        )
    }

    override suspend fun completeInteractiveAuth(
        profileDir: Path,
        continuationHandle: String,
        secret: String?,
    ): CompleteAuthResult = completeInteractiveAuth(profileDir, continuationHandle, secret, emptyMap())

    override suspend fun completeInteractiveAuth(
        profileDir: Path,
        continuationHandle: String,
        secret: String?,
        properties: Map<String, String?>,
    ): CompleteAuthResult {
        val store = pendingFlowStore(profileDir)
        val flow = store.load()
            ?: return CompleteAuthResult.Failure(
                "Unknown or expired continuation handle. Call auth begin again.",
                CompleteAuthResult.Reason.UNKNOWN_HANDLE,
            )
        if (flow.handle != continuationHandle) {
            return CompleteAuthResult.Failure(
                "Unknown or expired continuation handle. Call auth begin again.",
                CompleteAuthResult.Reason.UNKNOWN_HANDLE,
            )
        }
        if (java.time.Instant.parse(flow.expiresAt).isBefore(java.time.Instant.now())) {
            store.delete()
            return CompleteAuthResult.Failure("The sign-in window has passed. Call auth begin again.", CompleteAuthResult.Reason.EXPIRED)
        }
        val code = secret?.trim()?.takeIf { it.isNotEmpty() }
            ?: return CompleteAuthResult.Failure(
                "The code Dropbox showed is required: pipe it with --code-stdin.",
            )
        return newHttpClientForBegin().use { client ->
            val auth =
                DropboxAuth(
                    DropboxConfig(appKey = appKey(properties), tokenPath = profileDir, credentialProtector = credentialProtector),
                    client,
                )
            try {
                val token = auth.exchangeCodeNoRedirect(code, flow.verifier)
                auth.saveToken(token)
                store.delete()
                // Dropbox keeps no account name: one left by an earlier sign-in must not outlive this one.
                org.krost.unidrive.AccountName.write(profileDir, null)
                CompleteAuthResult.Success()
            } catch (e: org.krost.unidrive.AccountChangedException) {
                // Another account than the profile's: nothing was stored, and the spent code cannot be tried again.
                store.delete()
                CompleteAuthResult.Failure(e.message.orEmpty(), CompleteAuthResult.Reason.ACCOUNT_CHANGED)
            } catch (e: org.krost.unidrive.AccountUnverifiedException) {
                store.delete()
                CompleteAuthResult.Failure(e.message.orEmpty(), CompleteAuthResult.Reason.ACCOUNT_UNVERIFIED)
            } catch (e: org.krost.unidrive.AuthenticationException) {
                // A wrong or spent code stores nothing; the pending flow stays until it expires so the
                // same handle can try again with a freshly shown code.
                CompleteAuthResult.Failure("Dropbox refused the code: ${e.message}")
            }
        }
    }

    /** The pending no-redirect flow: the PKCE verifier and the expiry, kept for the completing process. */
    @kotlinx.serialization.Serializable
    data class PendingDropboxFlow(
        val handle: String,
        val verifier: String,
        val expiresAt: String,
    ) {
        override fun toString(): String = "PendingDropboxFlow(handle=$handle, verifier=${maskSecret(verifier)}, expiresAt=$expiresAt)"
    }

    private fun pendingFlowStore(profileDir: Path) =
        org.krost.unidrive.auth.CredentialStore(profileDir, PENDING_FLOW_FILE, PendingDropboxFlow.serializer(), protector = credentialProtector)

    internal companion object {
        const val PENDING_FLOW_FILE = "pending_dropbox_flow.json"
    }

    override fun checkCredentialHealth(
        properties: Map<String, String?>,
        profileDir: Path,
    ): CredentialHealth {
        if (properties["client_id"].isNullOrBlank() && System.getenv(DropboxConfig.CLIENT_ID_ENV).isNullOrBlank()) {
            return CredentialHealth.Missing("No client_id")
        }
        val tokenFile = profileDir.resolve(DropboxAuth.TOKEN_FILE)
        if (!Files.exists(tokenFile)) return CredentialHealth.Missing("No token.json")
        return try {
            // Through the store, so a protected token decodes and a plaintext one is rewritten protected on the way.
            val token =
                org.krost.unidrive.auth.CredentialStore(
                    profileDir,
                    DropboxAuth.TOKEN_FILE,
                    DropboxToken.serializer(),
                    protector = credentialProtector,
                ).load() ?: return CredentialHealth.Warning("token.json exists but could not be parsed")
            when {
                // A refresh token renews the short-lived access token on its own.
                token.refreshToken != null -> CredentialHealth.Ok
                token.isExpired -> CredentialHealth.ExpiresIn(0, "Access token expired, no refresh token — sign in again", remainingMs = 0)
                else -> {
                    val remainingMs = token.expiresAt - System.currentTimeMillis()
                    CredentialHealth.ExpiresIn(remainingMs / 3_600_000, "${remainingMs / 3_600_000}h", remainingMs = remainingMs)
                }
            }
        } catch (e: org.krost.unidrive.auth.CredentialLockedException) {
            // Locked (#797): neither signed out nor unparseable; the message names the file and vault.unlock.
            CredentialHealth.Warning(e.message ?: "token.json is sealed; unlock the vault")
        } catch (e: org.krost.unidrive.auth.CredentialBackendUnavailableException) {
            // #1174: kept in the Secret Service, which cannot be asked now (a locked keyring): waited for, as Internxt's.
            CredentialHealth.Missing(e.message ?: "the Secret Service is unavailable", retryable = true)
        } catch (_: Exception) {
            CredentialHealth.Warning("token.json exists but could not be parsed")
        }
    }

    override fun describeConnection(
        properties: Map<String, String?>,
        profileDir: Path,
    ): String {
        if (!isAuthenticated(properties, profileDir)) return "dropbox (no token)"
        // #964: a sealed token.json read in a process without the key is locked, not signed in (as OneDrive says it).
        return try {
            org.krost.unidrive.auth.CredentialStore(
                profileDir,
                DropboxAuth.TOKEN_FILE,
                DropboxToken.serializer(),
                protector = credentialProtector,
            ).load() ?: return "dropbox (token unreadable)"
            "dropbox (signed in)"
        } catch (e: org.krost.unidrive.auth.CredentialLockedException) {
            "dropbox (token locked: ${e.message})"
        } catch (_: Exception) {
            "dropbox (token unreadable)"
        }
    }

    override fun credentialPrompts(): List<PromptSpec> =
        listOf(PromptSpec(key = "client_id", label = "Dropbox app key (from the Dropbox App Console)"))

    override fun envVarMappings(): Map<String, String> = mapOf(DropboxConfig.CLIENT_ID_ENV to "client_id")
}
