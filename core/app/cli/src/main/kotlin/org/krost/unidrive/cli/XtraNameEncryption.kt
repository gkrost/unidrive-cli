package org.krost.unidrive.cli

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.sync.ProfileKeyEdit
import org.krost.unidrive.sync.RawProvider
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.editProfileKey
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.ParentCommand
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable

/**
 * Encryption of file and folder names and of the folder tree (X-tra names, #1007), prepared as an opt-in that is off
 * by default. A profile gets it only when the user turns it on for that profile with `profile set` and acknowledges the
 * current [DISCLAIMER] by its [DISCLAIMER_VERSION]; config.toml then records the accepted version beside the switch.
 *
 * The name format itself is not in this build ([available] is false). Until it is, turning it on is refused, and a
 * profile whose config.toml sets the switch anyway (a hand edit, a config from a newer engine) refuses to start: nothing
 * here would encrypt the names, and the user would believe they are hidden. The same holds for a switch without the
 * current acknowledgement, and for a profile that remembers the switch ([MARKER_FILE]) but no longer sets it.
 */
internal object XtraNameEncryption {
    const val KEY = "xtra_name_encryption"
    const val ACK_KEY = "xtra_name_encryption_acknowledged"
    const val ACK_OPTION = "--acknowledge-disclaimer"

    /** Raised whenever [DISCLAIMER] changes in substance: a profile that accepted an older text must accept again. */
    const val DISCLAIMER_VERSION = 1

    /** Beside state.db, like [XtraEncryptionMarker]: the profile remembers that its names were encrypted. */
    const val MARKER_FILE = "xtra-names-on"

    /** Whether this build encrypts names. False until the format of #1007 ships; tests turn it on. */
    @Volatile
    internal var available: Boolean = false

    const val DISCLAIMER_TITLE = "Encrypt file and folder names (X-tra)"

    val DISCLAIMER: String =
        """
        Read this before you turn on name encryption for this account.

        What it does
        - Universal Drive encrypts the name of every file and folder before it reaches the provider, and hides how your folders are nested. The provider stores your files under random-looking names in a flat layout.
        - File contents stay encrypted by X-tra as before. Name encryption works only together with X-tra content encryption and its symmetric key (aes-gcm-sym).

        What it does not hide
        - The provider still sees how many files you store, how large they are, when you upload or change them, and the network address you connect from.

        What changes for you
        - Only Universal Drive with your X-tra key shows the real names. The provider's website and apps, its search, previews, sharing links and version history show only encrypted names. Files shared from the provider's website cannot be used by the people you share them with.
        - Every computer that opens this account needs Universal Drive and the same X-tra key and passphrase.
        - Let only Universal Drive write to this account. Other programs that sync it, such as the provider's own app, see the encrypted names, and their renames, moves or conflict copies can make files unreadable.
        - Listing folders and opening files need more requests to the provider, so browsing is slower.
        - Very long names are stored in a shortened form, and the provider's limits on name and path length apply to the encrypted names, which are longer than the real ones.

        The risks you accept
        - If you lose the X-tra key or its passphrase, the names and the contents of your files cannot be recovered: not by Universal Drive, not by the provider. Back up the key first (unidrive xtra export-key).
        - Name encryption can be turned on only for an account that holds no files yet. Files already stored are not converted. Turning it off later does not decrypt the names already stored, and Universal Drive can then no longer read them. Turning it off is final for this account: its remote then holds files, so name encryption cannot be turned on for it again.
        - Name encryption is new and has not been reviewed by an independent auditor. Do not rely on it as the only protection for data whose names must never become known.

        By turning it on you confirm that you have read and understood this text and that you accept these limits and risks.
        """.trimIndent()

    fun isOn(rp: RawProvider?): Boolean = rp?.xtra_name_encryption == true

    fun acknowledged(rp: RawProvider): Boolean = rp.xtra_name_encryption_acknowledged == DISCLAIMER_VERSION

    /** For an edit that turns [KEY] on: the remote root through [probe] (the X-tra empty-remote check), with no --force. */
    fun probeOnTurnOn(
        key: String,
        current: RawProvider,
        edited: RawProvider,
        profile: String,
        probe: () -> Unit,
    ) {
        if (key == KEY && !isOn(current) && isOn(edited)) requireEmptyRemote(profile, probe)
    }

    /**
     * [editedText] with [ACK_KEY] following the switch: written as [DISCLAIMER_VERSION] when the edit of [KEY] turns
     * it on, or keeps it on with [acknowledge] given (a re-acknowledgement; [checkEdit] checks the version before
     * anything is written), removed when the edit leaves it off. Any other edit is returned as it is.
     */
    fun withAcknowledgement(
        key: String,
        current: RawProvider,
        editedText: String,
        profile: String,
        acknowledge: Int?,
    ): String {
        if (key != KEY) return editedText
        val on = runCatching { isOn(SyncConfig.parseRaw(editedText).providers[profile]) }.getOrDefault(false)
        // On → on without the option keeps the recorded version: re-setting the switch is no new acknowledgement.
        val line =
            when {
                on && (!isOn(current) || acknowledge != null) -> "$ACK_KEY = $DISCLAIMER_VERSION"
                !on -> null
                else -> return editedText
            }
        return (editProfileKey(editedText, profile, ACK_KEY, line) as? ProfileKeyEdit.Edited)?.text ?: editedText
    }

    /**
     * The guards of a `profile set` edit that touches name encryption. [acknowledge] is the value of [ACK_OPTION].
     * Turning it on needs, in this order: an engine that implements it (`feature_unavailable`), the current
     * acknowledgement (`acknowledgement_required`), content encryption on (`xtra_encryption_required`) with aes-gcm-sym
     * (`algorithm_unsupported`), and a profile without sync state (`state_present`, no --force: a profile that already
     * stored names in clear cannot hide them). With the switch already on, [ACK_OPTION] re-acknowledges: the same
     * checks without the state and remote ones, since nothing is turned on (the remedy of a start refused for a
     * missing or older acknowledgement, after [DISCLAIMER_VERSION] was raised). Turning it off with sync state needs
     * [force]. While it is on, xtra_encryption cannot go off and xtra_algorithm cannot leave aes-gcm-sym
     * (`xtra_name_encryption_on`).
     */
    @Suppress("ThrowsCount", "CyclomaticComplexMethod") // each refusal is its own typed answer
    fun checkEdit(
        key: String,
        current: RawProvider,
        edited: RawProvider,
        acknowledge: Int?,
        configDir: Path,
        profile: String,
        force: Boolean,
    ) {
        val turnsOn = !isOn(current) && isOn(edited)
        val turnsOff = isOn(current) && !isOn(edited)
        val reAcknowledges = key == KEY && isOn(current) && isOn(edited) && acknowledge != null
        val readsAcknowledgement = key == KEY && (turnsOn || reAcknowledges)
        if (acknowledge != null && !readsAcknowledgement) {
            throw ProfileCommandError("invalid_value", "$ACK_OPTION is only read when it turns $KEY on or keeps it on")
        }
        when {
            readsAcknowledgement -> {
                if (!available) {
                    throw ProfileCommandError(
                        "feature_unavailable",
                        "this engine does not implement name encryption yet; $KEY cannot be turned on or re-accepted for profile '$profile'",
                    )
                }
                if (acknowledge != DISCLAIMER_VERSION) {
                    val got = acknowledge?.let { " (got version $it)" }.orEmpty()
                    throw ProfileCommandError(
                        "acknowledgement_required",
                        "turning $KEY on needs the acknowledgement of the current disclaimer, version $DISCLAIMER_VERSION$got: " +
                            "read it with `unidrive xtra name-disclaimer`, then pass $ACK_OPTION $DISCLAIMER_VERSION",
                    )
                }
                if (edited.xtra_encryption != true) {
                    throw ProfileCommandError(
                        "xtra_encryption_required",
                        "$KEY needs X-tra content encryption: turn ${ProfileSettings.XTRA_ENCRYPTION} on for profile '$profile' first",
                    )
                }
                requireSymmetric(edited, "algorithm_unsupported", profile)
                if (turnsOn && ProfileSettings.hasSyncState(configDir.resolve(profile))) {
                    throw ProfileCommandError(
                        "state_present",
                        "profile '$profile' already has sync state; its names are stored in clear and are not converted. " +
                            "Name encryption can be turned on only for a profile that has not synced yet.",
                    )
                }
            }
            key == KEY && turnsOff -> {
                if (!force && ProfileSettings.hasSyncState(configDir.resolve(profile))) {
                    throw ProfileCommandError(
                        "state_present",
                        "profile '$profile' already has sync state; names already stored stay encrypted and this engine " +
                            "can no longer read them once $KEY is off. Pass --force to turn it off anyway.",
                    )
                }
            }
            (key == ProfileSettings.XTRA_ENCRYPTION || key == ProfileSettings.XTRA_ALGORITHM) && isOn(edited) -> {
                if (edited.xtra_encryption != true) {
                    throw ProfileCommandError(
                        "xtra_name_encryption_on",
                        "profile '$profile' encrypts its names, which needs ${ProfileSettings.XTRA_ENCRYPTION}; turn $KEY off first",
                    )
                }
                requireSymmetric(edited, "xtra_name_encryption_on", profile)
            }
        }
    }

    /**
     * Runs [probe] (the X-tra empty-remote check) and words its refusals for names: there is no --force, because names
     * stored in clear stay readable to the provider whatever is turned on later.
     */
    fun requireEmptyRemote(
        profile: String,
        probe: () -> Unit,
    ) {
        try {
            probe()
        } catch (@Suppress("SwallowedException") e: ProfileCommandError) { // re-worded, same token
            val why =
                when (e.token) {
                    "remote_not_empty" -> "the remote of profile '$profile' is not empty"
                    else -> "the remote of profile '$profile' could not be listed, so it is not known whether it is empty"
                }
            throw ProfileCommandError(
                e.token,
                "$why. Name encryption can be turned on only for an empty remote: names already stored stay readable to the provider.",
            )
        }
    }

    private fun requireSymmetric(
        edited: RawProvider,
        token: String,
        profile: String,
    ) {
        val algorithm = ProfileSettings.effectiveXtraAlgorithm(edited)
        if (algorithm != XtraAlgorithm.AES_GCM_SYM.configName) {
            throw ProfileCommandError(
                token,
                "$KEY needs ${ProfileSettings.XTRA_ALGORITHM} = \"${XtraAlgorithm.AES_GCM_SYM.configName}\" (the names are " +
                    "encrypted under a key derived from the symmetric master key); profile '$profile' has \"$algorithm\"",
            )
        }
    }

    /** The refusal line when [profile] must not start, null when it may. See the class comment. */
    fun startRefusal(
        profile: String,
        rp: RawProvider?,
        profileDir: Path,
    ): String? {
        val keep = "refusing to start, so no file or folder name is uploaded in clear while it should be hidden."
        if (rp != null && isOn(rp)) {
            if (!available) {
                return "profile '$profile' sets $KEY = true, but this engine does not implement name encryption; $keep " +
                    "Remove $KEY from the profile in config.toml to run it without name encryption."
            }
            if (!acknowledged(rp)) {
                return "profile '$profile' sets $KEY = true without the acknowledgement of the current disclaimer " +
                    "(version $DISCLAIMER_VERSION); $keep Turn it on with `unidrive profile set $profile $KEY true " +
                    "$ACK_OPTION $DISCLAIMER_VERSION` after reading `unidrive xtra name-disclaimer`."
            }
            if (rp.xtra_encryption != true) {
                return "profile '$profile' sets $KEY = true but not ${ProfileSettings.XTRA_ENCRYPTION} = true; $keep"
            }
            val algorithm = ProfileSettings.effectiveXtraAlgorithm(rp)
            if (algorithm != XtraAlgorithm.AES_GCM_SYM.configName) {
                return "profile '$profile' sets $KEY = true, which needs ${ProfileSettings.XTRA_ALGORITHM} = " +
                    "\"${XtraAlgorithm.AES_GCM_SYM.configName}\" (the names key derives from the symmetric master key), " +
                    "but it has \"$algorithm\"; $keep"
            }
            return null
        }
        if (!XtraNamesMarker.isSet(profileDir)) return null
        return "profile '$profile' encrypted its names (X-tra), but config.toml no longer sets $KEY = true; $keep " +
            "Restore $KEY = true, or turn it off on purpose with `unidrive profile set $profile $KEY false` " +
            "(names already stored stay encrypted)."
    }

    fun disclaimerJson() =
        buildJsonObject {
            put("ok", true)
            put("key", KEY)
            put("version", DISCLAIMER_VERSION)
            put("available", available)
            put("title", DISCLAIMER_TITLE)
            put("text", DISCLAIMER)
            put("acknowledge_option", "$ACK_OPTION $DISCLAIMER_VERSION")
        }
}

/** The profile remembers that its names were encrypted ([XtraNameEncryption.MARKER_FILE]), as [XtraEncryptionMarker] does for content. */
internal object XtraNamesMarker {
    fun isSet(profileDir: Path): Boolean = Files.exists(profileDir.resolve(XtraNameEncryption.MARKER_FILE))

    /** After a deliberate `profile set` of the switch: the marker follows [edited]. */
    fun follow(
        key: String,
        edited: RawProvider,
        profileDir: Path,
    ) {
        if (key != XtraNameEncryption.KEY) return
        val file = profileDir.resolve(XtraNameEncryption.MARKER_FILE)
        if (!XtraNameEncryption.isOn(edited)) {
            Files.deleteIfExists(file)
        } else if (!Files.exists(file)) {
            Files.createDirectories(profileDir)
            Files.writeString(file, "xtra_name_encryption was on for this profile; turn it off with `unidrive profile set <profile> ${XtraNameEncryption.KEY} false`.\n")
        }
    }
}

/** Refuses (exit 78, config-shaped) when [XtraNameEncryption.startRefusal] says so. */
internal fun Main.refuseIfXtraNamesBlocked(
    profile: String,
    rp: RawProvider?,
    profileDir: Path,
) {
    val line = XtraNameEncryption.startRefusal(profile, rp, profileDir) ?: return
    refuse("xtra_name_encryption_refused", line, listOf("Error: $line"), exitCode = MODE_REFUSAL_EXIT)
}

@Command(
    name = "name-disclaimer",
    description = [
        "Show what encrypting file and folder names (xtra_name_encryption) does and does not do, and the disclaimer " +
            "version that `profile set <profile> xtra_name_encryption true --acknowledge-disclaimer <version>` must name",
    ],
    mixinStandardHelpOptions = true,
)
class XtraNameDisclaimerCommand : Callable<Int> {
    @ParentCommand
    lateinit var xtraCmd: XtraCommand

    @Option(names = ["--json"], description = ["Print one JSON object: {ok, key, version, available, title, text, acknowledge_option}"])
    var json: Boolean = false

    override fun call(): Int {
        if (json) {
            printJson(XtraNameEncryption.disclaimerJson())
            return 0
        }
        println(XtraNameEncryption.DISCLAIMER_TITLE)
        println()
        println(XtraNameEncryption.DISCLAIMER)
        println()
        println("Disclaimer version ${XtraNameEncryption.DISCLAIMER_VERSION}.")
        if (XtraNameEncryption.available) {
            println(
                "To turn it on: unidrive profile set <profile> ${XtraNameEncryption.KEY} true " +
                    "${XtraNameEncryption.ACK_OPTION} ${XtraNameEncryption.DISCLAIMER_VERSION}",
            )
        } else {
            println("This engine does not implement name encryption yet; it cannot be turned on.")
        }
        return 0
    }
}
