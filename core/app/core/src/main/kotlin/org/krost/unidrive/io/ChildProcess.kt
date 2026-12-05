package org.krost.unidrive.io

/**
 * This process's own vault secret: it unlocks the credential vault and must not reach a child that does not
 * need it. The browser opener and the Linux keyring tool are third-party programs whose environment other
 * software on the machine can read. The autospawned daemon needs the secret; the mount co-daemon does not.
 */
public const val VAULT_PASSPHRASE_ENV: String = "UNIDRIVE_VAULT_PASS"

/**
 * The X-tra passphrase's env var, resolved like the vault's (env, a systemd credential, a console prompt). The
 * same exposure applies: a daemon started with it would pass it to every helper, a long-lived browser included.
 */
public const val XTRA_PASSPHRASE_ENV: String = "UNIDRIVE_XTRA_PASS"

/**
 * The env vars carrying this process's own passphrases, stripped from every third-party child's environment. A
 * helper that needs one is spawned elsewhere, with an environment this helper did not build.
 */
public val PASSPHRASE_ENVS: Set<String> = setOf(VAULT_PASSPHRASE_ENV, XTRA_PASSPHRASE_ENV)

/**
 * Removes every var in [PASSPHRASE_ENVS] from [this] environment in place. Separate from [childProcessBuilder]
 * because a test cannot seed a ProcessBuilder's inherited environment (a JVM cannot set its own): ChildProcessTest
 * drives this directly, and loosening it silently regresses the strip.
 */
public fun MutableMap<String, String>.stripPassphrases() {
    PASSPHRASE_ENVS.forEach(::remove)
}

/** A ProcessBuilder for [command] whose environment carries none of [PASSPHRASE_ENVS]. */
public fun childProcessBuilder(command: List<String>): ProcessBuilder =
    ProcessBuilder(command).apply { environment().stripPassphrases() }
