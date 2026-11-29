package org.krost.unidrive.cli

import org.krost.unidrive.SignInConsole
import org.krost.unidrive.io.Os
import org.krost.unidrive.io.childProcessBuilder
import java.io.IOException

/**
 * The [SignInConsole] of a human on a terminal: stdout, stderr, the platform's browser opener and [System.console].
 *
 * It lives in the CLI, not in `:app:core`, since the review of gkrost/unidrive-cli#1070: a provider has no reason to see
 * a terminal or a browser opener (the ADR core-app-contract puts browser launch on the client), and provider tests hand
 * in `RecordingSignInConsole` instead.
 */
internal object TerminalSignInConsole : SignInConsole {
    // archive#865: a real interactive terminal on stdin, not merely a Console handle. JDK 22+ hands out a Console even
    // when the streams are redirected (its isTerminal() then answers false).
    override val isInteractive: Boolean get() = System.console()?.isTerminal == true

    override fun show(line: String) = println(line)

    override fun warn(line: String) = System.err.println(line)

    override fun openBrowser(url: String) = openInBrowser(url)

    override fun readLine(prompt: String): String? = System.console()?.readLine(prompt)

    override fun readSecret(prompt: String): CharArray? = System.console()?.readPassword(prompt)
}

/**
 * UD-348: "open this URL in the user's default browser" for the OAuth authorization-code sign-ins.
 *
 * Uses the platform's opener directly (`rundll32` / `open` /
 * `xdg-open`) and does not touch `java.awt.Desktop` any more:
 * a jlink runtime image without `java.desktop` (~10 MB saved) would
 * throw `NoClassDefFoundError` on the old Desktop-first path — an
 * `Error`, which the previous `catch (Exception)` did not catch, so
 * the fallback never ran exactly where it was needed. `rundll32`
 * also avoids `cmd /c start`'s `&`-splits an OAuth URL's query
 * string into commands.
 *
 * Best effort: if no opener can be launched the failure is reported
 * on stderr and the flow continues — every caller prints the URL
 * itself so the user can paste it into a browser.
 */
internal fun openInBrowser(url: String) {
    val os = Os.of(System.getProperty("os.name"))
    val cmd = when {
        os.isWindows -> arrayOf("rundll32", "url.dll,FileProtocolHandler", url)
        os.isMac -> arrayOf("open", url)
        else -> arrayOf("xdg-open", url)
    }
    try {
        // ProcessBuilder, not Runtime.exec: the opener is a third-party program that must not inherit
        // UNIDRIVE_VAULT_PASS (issue#83 E).
        childProcessBuilder(cmd.toList()).start()
    } catch (e: IOException) {
        System.err.println("Could not open a browser (${e.message}); paste the printed URL manually.")
    }
}
