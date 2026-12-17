package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.krost.unidrive.AccountName
import org.krost.unidrive.sync.RawSyncConfig
import org.krost.unidrive.sync.SyncConfig
import java.nio.file.Files
import java.nio.file.Path

// Two profiles signed in to one account (#1458): each runs its own daemon over the same drive. The account is the name a
// sign-in keeps in the profile folder (AccountName), per provider type; S3 and localfs keep none and are never grouped.
// The name is personal data: only profile names are ever printed.

// The profiles of raw grouped by the account they are signed in to; only groups of two or more, each sorted.
private fun sharedAccountGroups(
    configDir: Path,
    raw: RawSyncConfig,
): List<Pair<String, List<String>>> =
    raw.providers
        .mapNotNull { (name, rp) ->
            val type = rp.type ?: name
            AccountName.read(configDir.resolve(name))?.lowercase()?.let { account -> (type to account) to name }
        }.groupBy({ it.first }, { it.second })
        .filterValues { it.size > 1 }
        .map { (key, names) -> key.first to names.sorted() }
        .sortedBy { it.second.first() }

private fun readRaw(configDir: Path): RawSyncConfig? =
    runCatching {
        val configPath = configDir.resolve("config.toml")
        if (Files.exists(configPath)) SyncConfig.parseRaw(Files.readString(configPath), configPath.toString()) else null
    }.getOrNull()

private fun List<String>.quoted(): String = joinToString(", ") { "'$it'" }

/**
 * `doctor`'s `shared_account` check for [profile], the profile being checked: a WARN naming it and the other profiles
 * signed in to the same account, from the account name files alone (no provider is asked). Null — no line — when
 * [profile] shares its account with no one (a pair elsewhere in the config is not its business), has no account name
 * yet, or the config cannot be read: doctor must still run on a wedged config.
 */
internal fun sharedAccountCheck(
    configDir: Path,
    profile: String,
): DoctorCommand.CheckResult? {
    val group = readRaw(configDir)?.let { sharedAccountGroups(configDir, it) }.orEmpty().firstOrNull { profile in it.second } ?: return null
    return DoctorCommand.CheckResult(
        "shared_account",
        DoctorCommand.Severity.WARN,
        "profiles ${group.second.quoted()} are signed in to the same ${group.first} account",
        listOf(
            "each of them runs its own daemon over that one drive: twice the listing calls, twice the state and cache, and what one mount writes is a remote change for the other",
            "a second profile of one account is legitimate (a mirror and a mount of the same account); this only says it is there",
        ),
    )
}

/**
 * The note for [profile]: the other profiles signed in to the account it is signed in to, or null when there are none
 * (or it has no account name yet).
 */
internal fun sharedAccountNote(
    configDir: Path,
    profile: String,
): String? {
    val others =
        readRaw(configDir)?.let { sharedAccountGroups(configDir, it) }.orEmpty()
            .firstOrNull { profile in it.second }?.second?.filter { it != profile }
            ?: return null
    return "profile '$profile' is signed in to the same account as ${others.quoted()}; each runs its own daemon over that one drive (`unidrive doctor` names them)"
}

/** Prints [sharedAccountNote] on stderr as one `Note:` line: a warning, never a refusal; stdout and `--json` stay as they are. */
internal fun warnSharedAccount(
    configDir: Path,
    profile: String,
) {
    sharedAccountNote(configDir, profile)?.let { System.err.println("Note: $it") }
}

/** After an `auth complete` or `auth login` reply: the note when the sign-in is done ("authenticated", not "pending"). */
internal fun warnAfterSignIn(
    main: Main,
    target: ProfileTarget,
    reply: JsonObject,
) {
    if ((reply["status"] as? JsonPrimitive)?.content == "authenticated") warnSharedAccount(main.configBaseDir(), target.name)
}
