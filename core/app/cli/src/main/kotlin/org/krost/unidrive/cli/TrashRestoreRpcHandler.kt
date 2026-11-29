package org.krost.unidrive.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import org.krost.unidrive.Capability
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.TrashRestoreOutcome
import org.krost.unidrive.http.UrlRedaction
import org.krost.unidrive.hydration.HydrationEvent
import org.krost.unidrive.io.ndjsonString
import org.krost.unidrive.restoreTrashItem
import org.krost.unidrive.sync.IpcServer
import org.slf4j.LoggerFactory

/**
 * The `trash.restore` verb (gkrost/unidrive-cli#664): put one item of the provider's own trash back in the folder it was
 * trashed from, what `trash restore --remote` does, served by the daemon's live provider. Write class
 * ([org.krost.unidrive.sync.IpcAuth.VERB_CLASSES]): the item moves in the cloud on the caller's say-so.
 *
 * - The request names the trash item's `id`, the one `trash list --remote` prints (on Internxt the item's own remote id, the
 *   one a client last saw on the row).
 * - The reply is `{"ok":true,"result":"restored","path":...}` (path null when the provider cannot name it), or a refusal
 *   whose `error` says why nothing moved: `not_in_trash`, `parent_gone` (the folder it came from is trashed or gone; the
 *   engine checks that itself, nothing is restored anywhere else), `name_taken`, `unsupported` (the provider declares no
 *   [Capability.RemoteTrashRestore]; `daemon.status` then does not list the capability), `missing_id`, or `provider_error`
 *   with the redacted message.
 * - A restore is learned like any remote change: the daemon runs [afterRestore] off the reply (a mount enumerates, so the
 *   restored rows land and a `view.invalidated` names them).
 */
class TrashRestoreRpcHandler(
    private val provider: CloudProvider,
    private val afterRestore: suspend (path: String?) -> Unit = {},
    private val launcher: CoroutineScope? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    // The restore is the provider's own code: whatever it throws is provider_error with the redacted message, so the daemon
    // keeps serving (cancellation is rethrown first).
    @Suppress("TooGenericExceptionCaught")
    suspend fun handle(jsonRequest: String): String {
        val body = jsonRequest.asJsonObjectOrNull()
        val id =
            (body?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
                ?: return MISSING_ID
        val outcome =
            try {
                withContext(io) { restoreTrashItem(provider, id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e.message?.let(UrlRedaction::redact) ?: e.javaClass.simpleName
                return """{"ok":false,"error":"provider_error","message":${ndjsonString(reason)}}"""
            }
        if (outcome !is TrashRestoreOutcome.Restored) return """{"ok":false,"error":"${outcome.wire}"}"""
        if (launcher != null) launcher.launch { afterRestore(outcome.path) } else afterRestore(outcome.path)
        return """{"ok":true,"result":"restored","path":${outcome.path?.let(::ndjsonString) ?: "null"}}"""
    }

    companion object {
        /** The verb, and the `daemon.status` capability that says the daemon's provider can serve it. */
        const val VERB = "trash.restore"

        private const val MISSING_ID = """{"ok":false,"error":"missing_id"}"""
    }
}

private val log = LoggerFactory.getLogger("org.krost.unidrive.cli.TrashRestoreRpcHandler")

/**
 * Registers `trash.restore` on [server] for every provider (one without the capability answers `unsupported`) and answers
 * whether `daemon.status` lists the capability. After a restore a mount daemon ([enumerate] non-null) enumerates, so the
 * restored rows land in the state, then publishes `view.invalidated` for the restored path and its folder; a mirror daemon
 * learns the restore at its next reconcile.
 */
internal fun registerTrashRestoreVerb(
    server: IpcServer,
    provider: CloudProvider,
    serveScope: CoroutineScope,
    publish: (HydrationEvent) -> Unit,
    enumerate: (suspend () -> Unit)?,
): Boolean {
    val handler = TrashRestoreRpcHandler(provider, afterRestore = trashRestoreFollowUp(publish, enumerate), launcher = serveScope)
    server.registerHandler(TrashRestoreRpcHandler.VERB) { _, json -> handler.handle(json) }
    return Capability.RemoteTrashRestore in provider.capabilities()
}

/** What a daemon does once a restore landed: a mount ([enumerate] non-null) enumerates, then publishes the invalidation. */
internal fun trashRestoreFollowUp(
    publish: (HydrationEvent) -> Unit,
    enumerate: (suspend () -> Unit)?,
): suspend (String?) -> Unit =
    { path ->
        if (enumerate != null) {
            try {
                enumerate()
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                log.warn("enumerate after a trash restore failed", e)
            }
            publish(restoredInvalidation(path))
        }
    }

/** The restored path and the folder it is in; a restore whose path the provider could not name invalidates the whole view. */
internal fun restoredInvalidation(path: String?): HydrationEvent.ViewInvalidated =
    if (path == null) {
        HydrationEvent.ViewInvalidated(paths = emptyList(), full = true)
    } else {
        HydrationEvent.ViewInvalidated(paths = listOf(path, path.substringBeforeLast('/').ifEmpty { "/" }).distinct())
    }
