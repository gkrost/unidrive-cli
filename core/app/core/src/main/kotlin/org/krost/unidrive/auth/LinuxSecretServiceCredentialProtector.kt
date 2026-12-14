package org.krost.unidrive.auth

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.krost.unidrive.FrozenNames
import org.krost.unidrive.ProductNames

/**
 * What [LinuxSecretServiceCredentialProtector.probe] found (#1412). [OK] takes a write; [LOCKED] is a desktop session
 * whose keyring refused it (locked, its unlock prompt dismissed or unanswered); the rest have no store to wait for.
 */
public enum class SecretServiceState {
    OK,
    LOCKED,
    HEADLESS,
    NO_SESSION_BUS,
    NOT_INSTALLED,
}

/** Linux Secret Service backend, driven through libsecret's `secret-tool` CLI. */
class LinuxSecretServiceCredentialProtector(
    private val executable: String = "secret-tool",
    private val timeoutSeconds: Long = 10,
    // Test seam: the environment the probe reads to tell a desktop session from a headless host.
    private val env: (String) -> String? = System::getenv,
) : CredentialProtector {
    override fun protect(id: String, plaintext: String): String {
        val key = keyFor(id)
        val revision = UUID.randomUUID().toString()
        run(storeArgs(key, revision), plaintext)
        // A stored copy that cannot be read back is removed, so no orphaned copy of the credential stays in the keyring.
        val retrieved =
            try {
                lookup(key, revision)
            } catch (e: CredentialProtectionException) {
                runCatching { clear(key, revision) }
                throw e
            }
        if (retrieved != plaintext) {
            clear(key, revision)
            throw CredentialProtectionException("Linux Secret Service did not verify stored credentials")
        }
        return "$STORED_PREFIX$revision"
    }

    override fun decode(id: String, stored: String): CredentialData {
        if (!stored.startsWith(STORED_PREFIX)) return CredentialData(stored, false)
        val revision = stored.removePrefix(STORED_PREFIX)
        if (runCatching { UUID.fromString(revision) }.isFailure) {
            throw CredentialProtectionException("Credential reference is invalid; refusing plaintext fallback")
        }
        return CredentialData(lookup(keyFor(id), revision), true)
    }

    override fun delete(id: String) {
        run(listOf("clear", "application", FrozenNames.SECRET_SERVICE_APPLICATION, "credential", keyFor(id)), "")
    }

    override fun discard(id: String, reference: String) {
        if (!reference.startsWith(STORED_PREFIX)) return
        val revision = reference.removePrefix(STORED_PREFIX)
        if (runCatching { UUID.fromString(revision) }.isSuccess) clear(keyFor(id), revision)
    }

    /** Whether the Secret Service takes a write now: [probe] is [SecretServiceState.OK]. */
    fun isReachable(): Boolean = probe() == SecretServiceState.OK

    /**
     * Whether the Secret Service takes a write, by the round trip [protect] makes: a throwaway entry (a random value,
     * no credential, its own label) stored, read back and cleared by its revision, so no other entry, nor another
     * process's probe, is touched. A lookup alone cannot tell (#1412): a locked gnome-keyring answers a search that has
     * no match without unlocking anything, and only the write then fails. A failed round trip is told apart by the
     * environment: no `secret-tool`, no session bus, a host without a desktop session (no `DISPLAY`, no
     * `WAYLAND_DISPLAY`, no graphical `XDG_SESSION_TYPE`; D-Bus may still have started a keyring nobody can unlock),
     * else a desktop keyring that is locked. Can take up to [timeoutSeconds] per step while a keyring waits for its
     * unlock prompt.
     */
    fun probe(): SecretServiceState {
        val key = keyFor(PROBE_ID)
        val revision = UUID.randomUUID().toString()
        val answered =
            try {
                run(storeArgs(key, revision, PROBE_LABEL), revision)
                lookup(key, revision) == revision
            } catch (_: SecretToolMissing) {
                return SecretServiceState.NOT_INSTALLED
            } catch (_: CredentialProtectionException) {
                false
            } finally {
                runCatching { clear(key, revision) }
            }
        return when {
            answered -> SecretServiceState.OK
            !hasSessionBus(env) -> SecretServiceState.NO_SESSION_BUS
            isHeadless(env) -> SecretServiceState.HEADLESS
            else -> SecretServiceState.LOCKED
        }
    }

    private fun lookup(key: String, revision: String): String =
        run(listOf("lookup", "application", FrozenNames.SECRET_SERVICE_APPLICATION, "credential", key, "revision", revision), "")
            .trimEnd('\n', '\r')

    private fun storeArgs(
        key: String,
        revision: String,
        label: String = "${ProductNames.PRODUCT_NAME} provider credentials",
    ): List<String> =
        listOf(
            "store",
            "--label=$label",
            "application",
            FrozenNames.SECRET_SERVICE_APPLICATION,
            "credential",
            key,
            "revision",
            revision,
        )

    private fun clear(key: String, revision: String) {
        run(listOf("clear", "application", FrozenNames.SECRET_SERVICE_APPLICATION, "credential", key, "revision", revision), "")
    }

    private val streamDrains = java.util.concurrent.Executors.newThreadPerTaskExecutor(java.lang.Thread.ofVirtual().factory())

    private fun run(
        args: List<String>,
        stdin: String,
    ): String {
        val process =
            runCatching { org.krost.unidrive.io.childProcessBuilder(listOf(executable) + args).start() }
                .getOrElse { throw SecretToolMissing(it) } // secret-tool is not installed or not runnable: waiting fixes nothing
        // Virtual threads, one per drain: on ForkJoinPool.commonPool() two blocking reads could park its few threads.
        val output = CompletableFuture.supplyAsync({
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }, streamDrains)
        val errorOutput = CompletableFuture.supplyAsync({
            process.errorStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }, streamDrains)
        val finished =
            runCatching {
                process.outputStream.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                    if (stdin.isNotEmpty()) writer.write(stdin)
                }
                process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            }.getOrElse {
                stop(process, output, errorOutput)
                processFailure(it)
            }
        if (!finished) {
            stop(process, output, errorOutput)
            processFailure(IllegalStateException("Linux Secret Service timed out; unlock the user keyring and retry"))
        }
        val response =
            runCatching { output.get(timeoutSeconds, TimeUnit.SECONDS) }.getOrElse {
                stop(process, output, errorOutput)
                processFailure(it)
            }
        val errors =
            runCatching { errorOutput.get(timeoutSeconds, TimeUnit.SECONDS) }.getOrElse {
                stop(process, output, errorOutput)
                processFailure(it)
            }
        if (process.exitValue() != 0) {
            // A lookup that completed and found nothing exits 1 without a word on either stream; a service that could
            // not be reached or unlocked says why on stderr. The first is final (the entry is gone), the second may pass.
            if (response.isBlank() && errors.isBlank()) throw CredentialProtectionException(NO_ENTRY_MESSAGE)
            processFailure(null)
        }
        return response
    }

    private fun stop(
        process: Process,
        output: CompletableFuture<String>,
        errorOutput: CompletableFuture<String>,
    ) {
        process.destroyForcibly()
        process.waitFor(1, TimeUnit.SECONDS)
        joinReader(output)
        joinReader(errorOutput)
    }

    private fun joinReader(reader: CompletableFuture<String>) {
        runCatching { reader.get(1, TimeUnit.SECONDS) }
        if (!reader.isDone) reader.cancel(true)
    }

    private fun processFailure(
        cause: Throwable?,
        retryable: Boolean = true,
    ): Nothing {
        val timedOut = cause?.message?.contains("timed out") == true
        val message =
            if (timedOut) {
                "Linux Secret Service timed out; unlock the user keyring and retry"
            } else {
                "Linux Secret Service is unavailable or locked; install libsecret-tools, unlock the user keyring, and retry"
            }
        throw if (retryable) CredentialBackendUnavailableException(message, cause) else CredentialProtectionException(message, cause)
    }

    private fun keyFor(id: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(id.toByteArray(StandardCharsets.UTF_8)))

    companion object {
        const val STORED_PREFIX = FrozenNames.CREDENTIAL_PREFIX_SECRET_SERVICE
        private const val PROBE_ID = "unidrive-secret-service-probe"
        private val PROBE_LABEL = "${ProductNames.PRODUCT_NAME} reachability probe"
        private const val NO_ENTRY_MESSAGE = "Linux Secret Service has no entry for this credential (it was removed); sign in again"
    }
}

/** `secret-tool` is not installed or not runnable: final, as waiting fixes nothing. */
private class SecretToolMissing(cause: Throwable) :
    CredentialProtectionException(
        "Linux Secret Service is unavailable or locked; install libsecret-tools, unlock the user keyring, and retry",
        cause,
    )

private val GRAPHICAL_SESSION_TYPES = setOf("x11", "wayland", "mir")

private fun hasSessionBus(env: (String) -> String?): Boolean =
    !env("DBUS_SESSION_BUS_ADDRESS").isNullOrBlank() ||
        env("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() }?.let { java.nio.file.Files.exists(java.nio.file.Path.of(it, "bus")) } == true

private fun isHeadless(env: (String) -> String?): Boolean =
    env("DISPLAY").isNullOrBlank() &&
        env("WAYLAND_DISPLAY").isNullOrBlank() &&
        env("XDG_SESSION_TYPE")?.lowercase() !in GRAPHICAL_SESSION_TYPES
