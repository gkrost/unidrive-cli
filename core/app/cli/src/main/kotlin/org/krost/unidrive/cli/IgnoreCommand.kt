package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.IpcEndpoint
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.ProfileInfo
import org.krost.unidrive.sync.ProfileMode
import org.krost.unidrive.sync.Reconciler
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.sync.ignore.CacheIgnoreSource
import org.krost.unidrive.sync.ignore.LocalRuleFiles
import org.krost.unidrive.sync.ignore.SyncRootIgnoreSource
import org.krost.unidrive.sync.ignore.UploadIgnore
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.Parameters
import picocli.CommandLine.ParentCommand
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.Callable

/**
 * `unidrive ignore check <path> [--json]` (#36, IG-6): why the profile keeps a path of its root from the cloud, or why
 * not. The answer is the `ignore.explain` reply in its own shape — `excluded`, `ignored`, `layer`, the deciding rule's
 * `file`, `line` and `pattern`, `decided_at`, `reason` and `exclude_pattern` — because it is that reply: with a daemon
 * the command sends the read verb and prints what it answers, without one it runs the same [IgnoreRpcHandler] over the
 * rules where this profile keeps them. A path outside the profile's root is refused (`outside_profile`, a usage error);
 * `is_dir` comes from the file system when the path exists. An `exclude_patterns` match is `excluded` beside an
 * `exclude_pattern`, never a layer.
 */
@Command(
    name = "ignore",
    mixinStandardHelpOptions = true,
    description = ["Inspect the profile's upload ignore rules"],
    subcommands = [IgnoreCommand.Check::class],
)
class IgnoreCommand {
    @ParentCommand
    lateinit var parent: Main

    @Command(
        name = "check",
        mixinStandardHelpOptions = true,
        description = [
            "Print whether a path inside the profile's root is kept local — by a rule file (.unidrive.ignore, an " +
                "honoured .gitignore), the account rules, the built-in defaults or an exclude_patterns entry — and " +
                "which rule file and line decided. With a running daemon the answer is its own (ignore.explain); " +
                "without one the rules are read where the profile keeps them.",
        ],
    )
    class Check : Callable<Int> {
        @ParentCommand
        lateinit var parent: IgnoreCommand

        @Parameters(
            index = "0",
            paramLabel = "<path>",
            description = ["A path inside the profile's root: absolute, or relative to the working directory"],
        )
        lateinit var path: String

        @Option(names = ["--json"], description = ["Print the verdict as one JSON object on stdout (the ignore.explain reply's shape)"])
        var json: Boolean = false

        override fun call(): Int {
            if (json) {
                @Suppress("TooGenericExceptionCaught")
                return try {
                    emitJson(checkPath(parent.parent, path).json())
                    0
                } catch (e: LifecycleError) {
                    emitJson(lifecycleErrorJson(e))
                    e.exitCode
                } catch (e: Exception) {
                    emitJson(lifecycleErrorJson(LifecycleError("internal_error", "unexpected failure: ${e.javaClass.simpleName}")))
                    1
                }
            }
            return try {
                println(checkPath(parent.parent, path).consoleLine())
                0
            } catch (e: LifecycleError) {
                System.err.println("ignore check: ${e.message}")
                e.exitCode
            }
        }
    }

    /** Test seams of `ignore check`; production uses the defaults and never reassigns them. */
    internal object Hooks {
        /** The IPC socket of a profile. */
        var socketPath: (String) -> Path = { IpcServer.defaultSocketPath(it) }

        /** How long a daemon may take to answer a read. */
        var daemonReplyTimeoutMs: Long = 120_000
    }
}

/** A usage error exits 2 (as picocli's own usage errors do). */
private const val USAGE_EXIT: Int = 2

/** The checked path as the engine asks it: the logical form (`/a/b`) of a path inside the profile's root. */
private class CheckedPath(
    val logical: String,
)

/**
 * [rawPath] inside [root] as the engine's logical path. A path outside the profile's root is a usage refusal: the
 * command answers for one profile only, and a verdict for another tree would be about rules the profile never reads.
 */
private fun checkedPath(
    root: Path,
    rawPath: String,
): CheckedPath {
    val base = root.toAbsolutePath().normalize()
    val local = Paths.get(rawPath).toAbsolutePath().normalize()
    if (!local.startsWith(base)) {
        throw LifecycleError(
            "outside_profile",
            "'$rawPath' is outside the profile's root ($base); ignore check answers for the paths of one profile",
            exitCode = USAGE_EXIT,
        )
    }
    val relative = base.relativize(local).toString().replace('\\', '/')
    return CheckedPath(logical = if (relative.isEmpty()) "/" else "/$relative")
}

/**
 * The answer of `ignore check`: the `ignore.explain` reply verbatim, and the one console line built from it.
 */
internal class IgnoreCheckAnswer(
    private val verdict: JsonObject,
) {
    /** The reply of `ignore.explain`, in its own shape. */
    fun json(): JsonObject = verdict

    /** One console line: the verdict, with the rule that decided it named. */
    fun consoleLine(): String {
        val path = verdict.member("path") ?: "?"
        val pattern = verdict.member("pattern")
        val file = verdict.member("file")
        val line = verdict.primitive("line")
        val excluded = verdict.member("excluded") == "true"
        val reason = verdict.member("reason")
        val where =
            when {
                file == null -> verdict.member("layer")?.let { "the $it layer" }
                line == null -> file
                else -> "$file:$line"
            }
        return when {
            !excluded && pattern == null -> "$path: not ignored"
            !excluded -> "$path: not ignored (\"$pattern\" in $where decides)"
            reason != null -> "$path: kept local (the rule file $file cannot be read: $reason)"
            pattern != null -> {
                val matched = verdict.member("decided_at")?.takeIf { it != path }?.let { ", matched $it" } ?: ""
                "$path: ignored by \"$pattern\" ($where$matched)"
            }
            else -> "$path: kept local by the exclude pattern \"${verdict.member("exclude_pattern")}\""
        }
    }
}

/** What `ignore check` came to. Throws [LifecycleError] for every refusal; nothing here exits the JVM. */
private fun checkPath(
    main: Main,
    rawPath: String,
): IgnoreCheckAnswer {
    val profile = main.resolveCurrentProfile()
    if (profile.mode == null) {
        throw LifecycleError(
            "mode_missing",
            ProfileMode.modelessMessage(profile.name, "ignore check"),
            exitCode = main.MODE_REFUSAL_EXIT,
        )
    }
    val logical = checkedPath(profile.syncRoot, rawPath).logical
    // A path that exists on disk says what it is; a missing one is asked as a file (the verb's default).
    val isDir = Files.isDirectory(Paths.get(rawPath).toAbsolutePath().normalize())
    val socket = IgnoreCommand.Hooks.socketPath(profile.name)
    if (daemonHoldsLock(main.providerConfigDir()) && Files.exists(socket)) {
        return viaDaemon(IpcEndpoint(socket, main.providerConfigDir(), profile.name), profile.name, logical, isDir)
    }
    return IgnoreCheckAnswer(viaLocal(main, profile, logical, isDir))
}

/**
 * The daemon answers: `ignore.explain`, a read verb, from the rules it reads at the same moment, so the verdict is what
 * its upload path decides. The reply is taken as it came — its shape is the handler's own.
 */
private fun viaDaemon(
    endpoint: IpcEndpoint,
    profileName: String,
    logical: String,
    isDir: Boolean,
): IgnoreCheckAnswer {
    val request =
        buildJsonObject {
            put("verb", "ignore.explain")
            put("path", logical)
            put("is_dir", isDir)
        }.toString()
    val reply =
        try {
            ipcRequest(endpoint, IpcAuth.Scope.READ, request, IgnoreCommand.Hooks.daemonReplyTimeoutMs)
        } catch (_: IOException) {
            throw notAnswering(profileName)
        }
    val json =
        when (reply) {
            is IpcReply.Line -> reply.text.asJsonObjectOrNull()
            IpcReply.Closed, IpcReply.TimedOut, IpcReply.NotWritten -> null
        } ?: throw notAnswering(profileName)
    if (json.member("ok") != "true") refusedByHandler(json)
    return IgnoreCheckAnswer(json)
}

private fun notAnswering(profileName: String): LifecycleError =
    LifecycleError(
        "daemon_not_answering",
        "the profile's daemon holds the profile but does not answer; check it with `unidrive -p $profileName daemon status`",
    )

/** A refusal of the verdict handler (`invalid_path`, ...): a path the engine cannot ask about. A usage error. */
private fun refusedByHandler(json: JsonObject): Nothing =
    throw LifecycleError(
        json.member("error") ?: "unknown",
        "the path cannot be asked about: ${json.member("error")}",
        exitCode = USAGE_EXIT,
    )

/**
 * No daemon: the same handler the daemon's verb runs, over the rules where this profile keeps them — a mirror reads
 * them from its sync root, a mount from its hydration cache and kept copies, with state.db saying which rule files the
 * cloud holds and which never-uploaded file lost its cache copy, as the one-shot `get` and `ls` read them. A rule file
 * only the cloud holds is not downloaded here: its folder is held back (`unreadable`), fail-closed as without a daemon
 * always. The exclude patterns are asked the way the daemon asks them: without the built-in defaults, which the ignore
 * rules carry as their own layer.
 */
private fun viaLocal(
    main: Main,
    profile: ProfileInfo,
    logical: String,
    isDir: Boolean,
): JsonObject {
    val config = main.loadSyncConfig()
    val settings = config.ignoreSettings(profile.name)
    val cacheRoot = SyncEngine.defaultHydrationCacheRoot()
    val db = if (profile.mode == ProfileMode.MOUNT) readStateDb(main) else null
    try {
        val source =
            if (profile.mode == ProfileMode.MOUNT) {
                CacheIgnoreSource(
                    SyncEngine.hydrationCacheRoot(cacheRoot, profile.name),
                    lost = { path -> db?.getEntry(path)?.let { !it.isFolder && it.isPendingUpload } == true },
                    kept = db?.let {
                        LocalRuleFiles.under(SyncEngine.ignoreRuleFilesRoot(cacheRoot, profile.name), it, settings.maxRuleFileBytes, writable = false)
                    },
                    inCloud = { path -> db?.getEntry(path)?.let { !it.isFolder && it.remoteId != null } == true },
                )
            } else {
                SyncRootIgnoreSource(profile.syncRoot, notDownloaded = { false }, listingPending = { false })
            }
        val patterns = config.effectiveExcludePatterns(profile.name).filterNot { it in SyncConfig.DEFAULT_EXCLUDE_PATTERNS }
        val handler =
            IgnoreRpcHandler(UploadIgnore(source, settings)) { path -> patterns.firstOrNull { Reconciler.matchesGlob(path, it) } }
        val request =
            buildJsonObject {
                put("path", logical)
                put("is_dir", isDir)
            }.toString()
        val json =
            handler.explain(request).asJsonObjectOrNull()
                ?: throw LifecycleError("ignore_check_failed", "the verdict was not an object")
        if (json.member("ok") != "true") refusedByHandler(json)
        return json
    } finally {
        db?.close()
    }
}

/** Read-only state.db, or null when there is none or it cannot be opened (as `ls` reads it). */
private fun readStateDb(main: Main): StateDatabase? {
    val dbFile = main.providerConfigDir().resolve("state.db")
    if (!Files.exists(dbFile)) return null
    return runCatching { StateDatabase(dbFile, readOnly = true).also { it.initialize() } }.getOrNull()
}

/** The member [key] of a reply, as text; null when absent or JSON null. */
private fun JsonObject.member(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

/** The member [key] of a reply, as its literal spelling ("1" for a number); null when absent or JSON null. */
private fun JsonObject.primitive(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString }?.content
