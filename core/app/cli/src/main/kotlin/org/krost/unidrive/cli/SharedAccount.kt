package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.krost.unidrive.AccountOwner
import org.krost.unidrive.sync.RawSyncConfig
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.SyncScope
import java.nio.file.Files
import java.nio.file.Path

// Two profiles signed in to one account (#1458): each runs its own daemon over the same drive. The account is the stable
// id a sign-in keeps in the profile folder (AccountOwner, docs/dev/specs/cli-account-name.md "Account owner"), per
// provider type. The display name is not an identity (two accounts of one person usually share it), so it is never the
// key. A profile without an id (S3, localfs, one not signed in since ids were kept) is never grouped. The id is personal
// data: only profile names are ever printed.

private class SharedGroup(val type: String, val names: List<String>)

// The profiles of raw grouped by the account they are signed in to; only groups of two or more, each sorted.
private fun sharedAccountGroups(
    configDir: Path,
    raw: RawSyncConfig,
): List<SharedGroup> =
    raw.providers
        .mapNotNull { (name, rp) ->
            val type = rp.type ?: name
            AccountOwner.read(configDir.resolve(name))?.lowercase()?.let { account -> (type to account) to name }
        }.groupBy({ it.first }, { it.second })
        .filterValues { it.size > 1 }
        .map { (key, names) -> SharedGroup(key.first, names.sorted()) }
        .sortedBy { it.names.first() }

private fun readRaw(configDir: Path): RawSyncConfig? =
    runCatching {
        val configPath = configDir.resolve("config.toml")
        if (Files.exists(configPath)) SyncConfig.parseRaw(Files.readString(configPath), configPath.toString()) else null
    }.getOrNull()

private fun groupOf(
    configDir: Path,
    raw: RawSyncConfig,
    profile: String,
): SharedGroup? = sharedAccountGroups(configDir, raw).firstOrNull { profile in it.names }

private fun List<String>.quoted(): String = joinToString(", ") { "'$it'" }

// A profile's sync_path, lower-cased (OneDrive compares paths without case); empty = the whole drive.
private fun scopeOf(
    raw: RawSyncConfig,
    profile: String,
): List<String> = SyncScope.normalize(raw.providers[profile]?.sync_path.orEmpty()).map { it.lowercase() }

private fun overlaps(
    a: List<String>,
    b: List<String>,
): Boolean = a.isEmpty() || b.isEmpty() || a.any { x -> b.any { y -> SyncScope.contains(x, listOf(y)) || SyncScope.contains(y, listOf(x)) } }

/**
 * `doctor`'s `shared_account` check for [profile], the profile being checked: an INFO line naming it and the other
 * profiles signed in to the same account, from the account id files alone (no provider is asked). INFO, not WARN: a
 * mirror and a mount of one account is legitimate, so the line never changes doctor's exit code. Null — no line — when
 * [profile] shares its account with no one (a pair elsewhere in the config is not its business), has no account id, or
 * the config cannot be read: doctor must still run on a wedged config.
 */
internal fun sharedAccountCheck(
    configDir: Path,
    profile: String,
): DoctorCommand.CheckResult? {
    val raw = readRaw(configDir) ?: return null
    val group = groupOf(configDir, raw, profile) ?: return null
    val own = scopeOf(raw, profile)
    val sharesFolders = group.names.any { it != profile && overlaps(own, scopeOf(raw, it)) }
    return DoctorCommand.CheckResult(
        "shared_account",
        DoctorCommand.Severity.INFO,
        "profiles ${group.names.quoted()} are signed in to the same ${group.type} account",
        listOf(
            if (sharesFolders) {
                "each of them runs its own daemon over that one drive: twice the listing calls, twice the state and cache, and what one mount writes is a remote change for the other"
            } else {
                "each of them runs its own daemon over that one drive: twice the listing calls, twice the state and cache; their sync_path scopes do not overlap, so neither writes into the other's folders"
            },
            "a second profile of one account is legitimate (a mirror and a mount of the same account); this only says it is there",
            "the account is the id a sign-in keeps in the profile folder; a sign-out keeps it, so a signed-out profile is named until its state is deleted (`logout --delete-state`, `profile remove`)",
        ),
    )
}

/**
 * The note for [profile]: the other profiles signed in to the account it is signed in to, or null when there are none
 * (or it has no account id yet).
 */
internal fun sharedAccountNote(
    configDir: Path,
    profile: String,
): String? {
    val raw = readRaw(configDir) ?: return null
    val others = groupOf(configDir, raw, profile)?.names?.filter { it != profile } ?: return null
    return "profile '$profile' is signed in to the same account as ${others.quoted()}; each runs its own daemon over that one drive (`unidrive doctor` names them)"
}

/** Prints [sharedAccountNote] on stderr as one `Note:` line: a warning, never a refusal; stdout stays as it is. */
internal fun warnSharedAccount(
    configDir: Path,
    profile: String,
) {
    sharedAccountNote(configDir, profile)?.let { System.err.println("Note: $it") }
}

/** [reply] with [sharedAccountNote] appended to its `warnings` array (additive), so a front-end parsing stdout sees it. */
internal fun withSharedAccountWarning(
    configDir: Path,
    profile: String,
    reply: JsonObject,
): JsonObject {
    val note = sharedAccountNote(configDir, profile) ?: return reply
    val earlier = (reply["warnings"] as? JsonArray).orEmpty()
    return JsonObject(reply + ("warnings" to JsonArray(earlier + JsonPrimitive(note))))
}

/**
 * After an `auth complete` or `auth login` reply: the note in its `warnings` when the sign-in is done ("authenticated",
 * not "pending"). The reply is stdout in both modes, so the note travels in it and not on stderr.
 */
internal fun withSharedAccountAfterSignIn(
    main: Main,
    target: ProfileTarget,
    reply: JsonObject,
): JsonObject =
    if ((reply["status"] as? JsonPrimitive)?.content == "authenticated") withSharedAccountWarning(main.configBaseDir(), target.name, reply) else reply
