package org.krost.unidrive.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.Capability
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.TrashItem
import org.krost.unidrive.http.UrlRedaction
import org.krost.unidrive.ipc.ErrorReply
import org.krost.unidrive.ipc.IpcErrorTokens

/**
 * The `trash.purge` verb: deletes the named items of the provider's own trash for good, what `trash purge --remote --id`
 * does, served by the daemon's live provider and its unlocked credentials. WRITE class like `trash.restore` and not
 * presence-guarded, as the CLI's by-id purge has only its `--yes` consent; emptying the whole trash stays `trash.empty`
 * (presence-guarded) and has no form here.
 *
 * - The request names `ids`: a non-empty array of non-empty strings, the ids `trash.list` answers. A repeated id counts once.
 * - The daemon lists the trash first; every id must name exactly one item of it, or the request is refused with
 *   `not_in_trash` and the `ids` that do not, and nothing is purged. Only the listed items go to the provider
 *   ([CloudProvider.purgeTrash]), so a caller can only name items the provider itself holds in the trash.
 * - The reply is `{"ok":true,"result":"purged","count":N}`, the words of `trash purge --remote --id ... --json`.
 * - Refusals: `unsupported` (the provider declares no [Capability.RemoteTrash]; checked first), `missing_ids` (absent, not
 *   an array, or empty), `invalid_ids` (a member that is not a non-empty string), `not_in_trash`, `provider_error` with the
 *   redacted message. A provider that refuses a selective purge (its API cannot delete conditional on the trash status)
 *   answers `provider_error` with its reason.
 * - After a purge the daemon runs [afterPurge] off the reply (the quota refresh).
 */
class TrashPurgeRpcHandler(
    private val provider: CloudProvider,
    private val afterPurge: suspend () -> Unit = {},
    private val launcher: CoroutineScope? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    // The listing and the purge are the provider's own code: whatever they throw is provider_error with the redacted
    // message, so the daemon keeps serving (cancellation is rethrown first).
    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    suspend fun handle(jsonRequest: String): String {
        if (Capability.RemoteTrash !in provider.capabilities()) return refusal(IpcErrorTokens.Unsupported)
        val array = jsonRequest.asJsonObjectOrNull()?.get("ids") as? JsonArray
        if (array == null || array.isEmpty()) return refusal(IpcErrorTokens.MissingIds)
        val ids =
            array.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeIf { s -> s.isNotEmpty() } ?: return refusal(IpcErrorTokens.InvalidIds) }
                .distinct()
        val outcome =
            try {
                withContext(io) {
                    val byId = provider.listTrash().groupBy { it.id }
                    val unknown = ids.filter { byId[it]?.size != 1 }
                    if (unknown.isNotEmpty()) {
                        Outcome.NotInTrash(unknown)
                    } else {
                        val selected: List<TrashItem> = ids.map { byId.getValue(it).single() }
                        provider.purgeTrash(selected)
                        Outcome.Purged(selected.size)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e.message?.let(UrlRedaction::redact) ?: e.javaClass.simpleName
                return ErrorReply(error = IpcErrorTokens.ProviderError.token, message = reason).encode()
            }
        return when (outcome) {
            is Outcome.NotInTrash ->
                buildJsonObject {
                    put("ok", false)
                    put("error", IpcErrorTokens.NotInTrash.token)
                    put("ids", buildJsonArray { outcome.ids.forEach { add(it) } })
                }.toString()
            is Outcome.Purged -> {
                if (launcher != null) launcher.launch { afterPurge() } else afterPurge()
                """{"ok":true,"result":"purged","count":${outcome.count}}"""
            }
        }
    }

    private sealed interface Outcome {
        // Ids the listing does not hold exactly once: nothing was purged.
        class NotInTrash(
            val ids: List<String>,
        ) : Outcome

        class Purged(
            val count: Int,
        ) : Outcome
    }

    companion object {
        /** The verb, and the `daemon.status` capability that says the daemon's provider can serve it. */
        const val VERB = "trash.purge"

        private fun refusal(token: IpcErrorTokens) = """{"ok":false,"error":"${token.token}"}"""
    }
}
