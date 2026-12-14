package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.IpcAuthException
import org.krost.unidrive.sync.IpcEndpoint
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.ProfileMode
import java.io.IOException

/**
 * gkrost/universal-drive-core#1450: `get` and `free` on a mount profile. A mount profile's files live in its daemon's
 * hydration cache, not in a sync root, so both verbs ask the daemon: `hydration.hydrate` and `hydration.dehydrate` over
 * an owner-token connection, after a `hydration.stat` that tells a file from a folder and an unknown path. With no
 * daemon running they start it first, as `mount` and `refresh` do (owner decision 2026-12-14); a profile another
 * process holds starts nothing. `get <folder>` hydrates each file below it once; those copies stay evictable.
 * `free <folder>` is refused, as on a mirror profile. The daemon's own refusals apply: `dehydrate` answers `busy`
 * while a handle is open, a transfer runs, or the copy holds changes the cloud has not received; `busy` exits [BUSY_EXIT]
 * so a script can retry. `--concurrency` and `--delay-ms` of `get` apply to a folder's files as on a mirror profile.
 */
internal fun Main.mountRouteOrMirror(
    verb: String,
    mountRoute: (Main) -> Int,
): Int? {
    if (resolveCurrentProfile().mode == ProfileMode.MOUNT) return mountRoute(this)
    requireMirrorProfile(verb)
    return null
}

internal fun mountGet(
    main: Main,
    rawPath: String,
    concurrency: Int,
    delayMs: Long,
): Int = MountHydration(main, "get").get(LsCommand.normalizeLsPath(rawPath), concurrency, delayMs)

internal fun mountFree(
    main: Main,
    rawPath: String,
): Int = MountHydration(main, "free").free(LsCommand.normalizeLsPath(rawPath))

/** A refusal that is worth retrying later (busy, paused): EX_TEMPFAIL. */
internal const val BUSY_EXIT: Int = 75

// How long one hydration.hydrate is waited for. Closing the connection cancels the download, so this bounds a single
// file's download; the daemon's own stall watchdog ends a download that stops moving long before it.
private const val HYDRATE_REPLY_TIMEOUT_MS = 4L * 60 * 60 * 1000
private const val SHORT_REPLY_TIMEOUT_MS = 120_000L

// The list-entry members that mark the root of a namespace a folder walk does not enter: a view (Recents, Shared, ...), the
// trash, the backups. Their items are elsewhere in the drive, or not the drive's at all.
private val NAMESPACE_ROOT_MEMBERS = listOf("view", "trash_root", "backups_root")

internal class MountHydration(
    private val main: Main,
    private val verb: String,
) {
    private val profile = main.resolveCurrentProfile().name
    private val endpoint = IpcEndpoint(IpcServer.defaultSocketPath(profile), main.providerConfigDir(), profile)
    private val nothing =
        when (verb) {
            "free" -> "nothing was freed"
            "get" -> "nothing was downloaded"
            "pin" -> "nothing was pinned"
            else -> "nothing was changed"
        }

    /** The daemon's answer to one request, or the exit code once the problem has been said. */
    sealed interface Answer {
        class Ok(val json: JsonObject) : Answer

        class Refused(val token: String, val message: String?) : Answer

        class Stop(val exit: Int) : Answer
    }

    fun free(path: String): Int {
        startDaemon()?.let { return it }
        val entry =
            when (val stat = stat(path)) {
                is Answer.Ok -> stat.json["entry"] as? JsonObject
                is Answer.Refused -> return refusal(stat, path)
                is Answer.Stop -> return stat.exit
            }
        if (entry.flag("folder")) {
            System.err.println("free: '$path' is a folder; free frees one file at a time, and nothing was freed.")
            return 1
        }
        pinningRule(main, path)?.let { rule ->
            System.err.println("free: '$path' is pinned by rule '$rule'; unpin it first. Nothing was freed.")
            return 1
        }
        return when (val r = ask("hydration.dehydrate", path, SHORT_REPLY_TIMEOUT_MS)) {
            is Answer.Ok -> 0.also { println("Freed $path") }
            is Answer.Refused -> refusal(r, path)
            is Answer.Stop -> r.exit
        }
    }

    fun get(
        path: String,
        concurrency: Int,
        delayMs: Long,
    ): Int {
        startDaemon()?.let { return it }
        val entry =
            if (path == "/") {
                null // the root has no row; it is a folder
            } else {
                when (val stat = stat(path)) {
                    is Answer.Ok -> stat.json["entry"] as? JsonObject
                    is Answer.Refused -> return refusal(stat, path)
                    is Answer.Stop -> return stat.exit
                }
            }
        if (entry.flag("excluded")) {
            System.err.println("get: skipped excluded item: $path")
            return GetCommand.EXCLUDED_EXIT
        }
        if (path == "/" || entry.flag("folder")) return getFolder(path, concurrency, delayMs)
        return when (val r = ask("hydration.hydrate", path, HYDRATE_REPLY_TIMEOUT_MS)) {
            is Answer.Ok -> 0.also { println(if (entry.flag("hydrated")) "Already local: $path" else "Downloaded $path") }
            is Answer.Refused -> refusal(r, path)
            is Answer.Stop -> r.exit
        }
    }

    // Each file below [folder] once, in the daemon's listing, [concurrency] at a time and [delayMs] apart; one that fails is
    // named and the rest go on. Only real folders are walked: a view's root (Recents, Shared, ...), the trash and the backups
    // list items that live elsewhere or are not this drive's, and every entry must lie below the folder that listed it.
    private fun getFolder(
        folder: String,
        concurrency: Int,
        delayMs: Long,
    ): Int {
        val walk =
            when (val w = walk(folder)) {
                is Walk.Stop -> return w.exit
                is Walk.Done -> w
            }
        val outcomes = hydrateAll(walk.files.map { it.first }, concurrency, delayMs)
        outcomes.firstNotNullOfOrNull { (it as? Answer.Stop)?.exit }?.let { return it }
        // A file the listing already called local can still be refused (busy, its copy vanished): it is either
        // already local or skipped, never both, or the fetched count goes negative.
        val failed = walk.files.zip(outcomes).count { (file, o) -> !file.second && o is Answer.Refused }
        val local = walk.files.count { it.second }
        val fetched = walk.files.size - failed - local
        val listed = if (walk.incomplete.isEmpty()) "" else " listed so far"
        println(
            "Fetched $fetched of the ${walk.files.size} file(s)$listed under $folder into the daemon's cache " +
                "($local already local, $failed skipped, ${walk.excluded} excluded); the cache keeps them until it needs the room.",
        )
        if (walk.incomplete.isNotEmpty()) {
            System.err.println("get: the daemon's listing of ${walk.incomplete.joinToString()} is not complete yet (its first scan still runs); run get again later.")
            return GetCommand.SKIPPED_EXIT
        }
        return if (failed > 0) GetCommand.SKIPPED_EXIT else 0
    }

    private sealed interface Walk {
        class Done(val files: List<Pair<String, Boolean>>, val excluded: Int, val incomplete: List<String>) : Walk

        class Stop(val exit: Int) : Walk
    }

    // The files below [folder] with whether each is local already, from the daemon's listings; each folder is listed once.
    private fun walk(folder: String): Walk {
        val files = mutableListOf<Pair<String, Boolean>>()
        val incomplete = mutableListOf<String>()
        var excluded = 0
        val visited = HashSet<String>()
        val pending = ArrayDeque(listOf(folder))
        while (pending.isNotEmpty()) {
            val prefix = pending.removeFirst()
            if (!visited.add(prefix)) continue
            val reply =
                when (val r = ask("hydration.list", prefix, SHORT_REPLY_TIMEOUT_MS, member = "prefix")) {
                    is Answer.Ok -> r.json
                    is Answer.Refused -> return Walk.Stop(refusal(r, prefix))
                    is Answer.Stop -> return Walk.Stop(r.exit)
                }
            if ((reply["complete"] as? JsonPrimitive)?.content == "false") incomplete += prefix
            val below = if (prefix == "/") "/" else "$prefix/"
            for (e in (reply["entries"] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { it as? JsonObject }) {
                val path = e.text("path") ?: continue
                if (!path.startsWith(below) || NAMESPACE_ROOT_MEMBERS.any { e.containsKey(it) && e[it] != JsonPrimitive(false) }) continue
                when {
                    e.flag("excluded") -> excluded++
                    e.flag("folder") -> pending.addLast(path)
                    else -> files += path to e.flag("hydrated")
                }
            }
        }
        return Walk.Done(files, excluded, incomplete)
    }

    private fun hydrateAll(
        files: List<String>,
        concurrency: Int,
        delayMs: Long,
    ): List<Answer> {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(concurrency.coerceAtMost(files.size.coerceAtLeast(1)))
        try {
            val futures =
                files.mapIndexed { i, file ->
                    if (i > 0 && delayMs > 0) Thread.sleep(delayMs) // --delay-ms: the pause between download starts
                    pool.submit<Answer> {
                        ask("hydration.hydrate", file, HYDRATE_REPLY_TIMEOUT_MS).also { r ->
                            when (r) {
                                is Answer.Ok -> println("  $file")
                                is Answer.Refused -> println("  $file... skipped (${r.token}${r.message?.let { ": $it" } ?: ""})")
                                is Answer.Stop -> Unit
                            }
                        }
                    }
                }
            return futures.map { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    // archive#142: the first client starts the profile's daemon. Null when one serves; else the exit code, said already.
    fun startDaemon(): Int? =
        DaemonAutospawn.ensureDaemonRunning(
            profileName = profile,
            configDir = main.providerConfigDir(),
            socketPath = endpoint.socketPath,
            // A locked daemon answers vault_locked below, which says so once.
            probe = { name, socket -> DaemonAutospawn.daemonAnswers(name, socket, main.providerConfigDir(), err = {}) },
        )

    // A daemon whose first scan has not completed knows a folder's rows once the folder is listed, as the mount lists it
    // (gkrost/unidrive-cli#27): an unknown path is asked again after the folders above it were listed, from the root down.
    private fun stat(path: String): Answer {
        val first = ask("hydration.stat", path, SHORT_REPLY_TIMEOUT_MS)
        if (first !is Answer.Refused || first.token != "unknown_path") return first
        val names = path.trim('/').split('/').dropLast(1)
        for (depth in 0..names.size) {
            val folder = "/" + names.take(depth).joinToString("/")
            (ask("hydration.list", folder, SHORT_REPLY_TIMEOUT_MS, member = "prefix") as? Answer.Stop)?.let { return it }
        }
        return ask("hydration.stat", path, SHORT_REPLY_TIMEOUT_MS)
    }

    fun ask(
        requestVerb: String,
        path: String,
        timeoutMs: Long,
        member: String = "path",
    ): Answer {
        val request =
            buildJsonObject {
                put("verb", requestVerb)
                put(member, if (member == "prefix" && path == "/") "" else path)
            }.toString()
        val reply =
            try {
                ipcRequest(endpoint, IpcAuth.Scope.FULL, request, timeoutMs)
            } catch (e: IpcAuthException) {
                System.err.println("$verb: the daemon of profile '$profile' refused the connection (${e.message}); $nothing.")
                return Answer.Stop(1)
            } catch (_: IOException) {
                return Answer.Stop(notAnswering())
            }
        val json =
            when (reply) {
                is IpcReply.Line -> reply.text.asJsonObjectOrNull()
                IpcReply.NotWritten -> return Answer.Stop(notAnswering())
                IpcReply.TimedOut -> return Answer.Stop(1).also {
                    System.err.println("$verb: no answer from the daemon for '$path' within ${timeoutMs / 60_000} min; the request was given up. Run $verb again.")
                }
                IpcReply.Closed -> null
            } ?: run {
                System.err.println("$verb: the daemon took the request for '$path' but did not answer; it may still finish.")
                return Answer.Stop(1)
            }
        if (json.isOkReply()) return Answer.Ok(json)
        return Answer.Refused(json.text("error") ?: "unknown", json.text("message"))
    }

    private fun notAnswering(): Int {
        System.err.println("$verb: the daemon of profile '$profile' does not answer; $nothing. Check it with `unidrive -p $profile daemon status`.")
        return 1
    }

    fun refusal(
        r: Answer.Refused,
        path: String,
    ): Int {
        val line =
            when (r.token) {
                "unknown_path" -> return 1.also { System.err.println("Not tracked: $path") }
                "busy" ->
                    if (verb == "free") {
                        "free: '$path' is open, transferring or has changes not yet uploaded; nothing was freed. Close it, or let the upload finish, and try again."
                    } else {
                        "get: '$path' is being moved or written; nothing was downloaded. Try again shortly."
                    }
                "paused" -> "$verb: the daemon of profile '$profile' is paused; $nothing. Resume it, then try again."
                "vault_locked" -> return 1.also { System.err.println("$verb: ${lockedDaemonMessage(profile)}") }
                else -> return 1.also { System.err.println("$verb: the daemon refused '$path': ${r.token}${r.message?.let { " ($it)" } ?: ""}; $nothing.") }
            }
        System.err.println(line)
        return BUSY_EXIT
    }

    private fun JsonObject?.flag(key: String): Boolean = (this?.get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.content == "true"

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
