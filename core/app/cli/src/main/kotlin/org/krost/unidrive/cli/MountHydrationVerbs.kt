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
 * while a handle is open, a transfer runs, or the copy is the only one; `busy` exits [BUSY_EXIT] so a script can retry.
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
): Int = MountHydration(main, "get").get(LsCommand.normalizeLsPath(rawPath))

internal fun mountFree(
    main: Main,
    rawPath: String,
): Int = MountHydration(main, "free").free(LsCommand.normalizeLsPath(rawPath))

/** A refusal that passes by itself (busy, paused): EX_TEMPFAIL. */
internal const val BUSY_EXIT: Int = 75

// How long a hydration.hydrate may take: a large file is a long download, and closing the connection cancels it.
private const val HYDRATE_REPLY_TIMEOUT_MS = 24L * 60 * 60 * 1000
private const val SHORT_REPLY_TIMEOUT_MS = 120_000L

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
        return when (val r = ask("hydration.dehydrate", path, SHORT_REPLY_TIMEOUT_MS)) {
            is Answer.Ok -> 0.also { println("Freed $path") }
            is Answer.Refused -> refusal(r, path)
            is Answer.Stop -> r.exit
        }
    }

    fun get(path: String): Int {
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
        if (path == "/" || entry.flag("folder")) return getFolder(path)
        if (entry.flag("excluded")) {
            System.err.println("get: skipped excluded item: $path")
            return GetCommand.EXCLUDED_EXIT
        }
        return when (val r = ask("hydration.hydrate", path, HYDRATE_REPLY_TIMEOUT_MS)) {
            is Answer.Ok -> 0.also { println("Downloaded $path") }
            is Answer.Refused -> refusal(r, path)
            is Answer.Stop -> r.exit
        }
    }

    // Each file below [folder] once, in the daemon's listing; one that fails is named and the rest go on.
    private fun getFolder(folder: String): Int {
        val files = mutableListOf<String>()
        var excluded = 0
        val pending = ArrayDeque(listOf(folder))
        while (pending.isNotEmpty()) {
            val prefix = pending.removeFirst()
            val listing =
                when (val r = ask("hydration.list", prefix, SHORT_REPLY_TIMEOUT_MS, member = "prefix")) {
                    is Answer.Ok -> LsCommand.parseListEntries(r.json)
                    is Answer.Refused -> return refusal(r, prefix)
                    is Answer.Stop -> return r.exit
                }
            for (e in listing) {
                when {
                    e.excluded -> excluded++
                    e.isFolder -> pending.addLast(e.path)
                    else -> files += e.path
                }
            }
        }
        var failed = 0
        for (file in files) {
            when (val r = ask("hydration.hydrate", file, HYDRATE_REPLY_TIMEOUT_MS)) {
                is Answer.Ok -> println("  $file")
                is Answer.Refused -> {
                    failed++
                    println("  $file... skipped (${r.token}${r.message?.let { ": $it" } ?: ""})")
                }
                is Answer.Stop -> return r.exit
            }
        }
        println("Downloaded ${files.size - failed} of ${files.size} file(s) under $folder ($failed skipped, $excluded excluded)")
        return if (failed > 0) GetCommand.SKIPPED_EXIT else 0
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
                IpcReply.Closed, IpcReply.TimedOut -> null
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
                        "free: '$path' is open or transferring; nothing was freed. Close it and try again."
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
