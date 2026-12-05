package org.krost.unidrive

/**
 * Everything an interactive sign-in shows, opens or asks, owned by the client. A provider never prints, reads a
 * console or launches a browser itself: [CloudProvider.signIn] goes through the console its caller hands in (the
 * CLI's terminal console, which also opens the browser; a fake in tests).
 *
 * Separate from [ProviderFactory.beginInteractiveAuth]: that two-step handshake is the console-free sign-in
 * (`auth begin` / `auth complete`) and only OneDrive's device code and Dropbox's pasted code have one. OneDrive's
 * browser sign-in holds a loopback redirect for the whole wait, and Internxt's email, password and two-factor
 * prompts (with retries) have no begin/complete at all.
 */
interface SignInConsole {
    /** False when nobody can answer [readLine] or [readSecret] (no terminal): a flow that needs them refuses. */
    val isInteractive: Boolean

    fun show(line: String)

    fun warn(line: String)

    /** Opens [url] in the user's browser, best effort: the flow shows the URL as well. */
    fun openBrowser(url: String)

    /** One line typed after [prompt], or null when there is no input. */
    fun readLine(prompt: String): String?

    /** A secret typed after [prompt] without echo, or null when there is no input. The caller zeroes it. */
    fun readSecret(prompt: String): CharArray?
}
