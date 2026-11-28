package org.krost.unidrive

/**
 * gkrost/unidrive-cli#267: everything an interactive sign-in shows, opens or asks, owned by the client. A provider never
 * prints, reads a console or launches a browser itself: [CloudProvider.signIn] does it all through the console its caller
 * hands in. The CLI hands in its terminal console (`:app:cli`, with the browser opener: the ADR core-app-contract puts
 * browser launch on the client); a test hands in a fake.
 *
 * Why next to [ProviderFactory.beginInteractiveAuth] and not through it: that two-step handshake is the console-free
 * sign-in (`auth begin` / `auth complete`, the Windows client) and only OneDrive's device code and Dropbox's pasted code
 * have one. The terminal's sign-ins do not fit two calls: OneDrive's browser sign-in holds a loopback redirect for the
 * whole wait, and Internxt's email, password and two-factor prompts (with retries) have no begin/complete at all.
 */
interface SignInConsole {
    /** False when nobody can answer [readLine] or [readSecret] (no interactive terminal): a flow that needs them refuses. */
    val isInteractive: Boolean

    /** One line of the sign-in's text (the URL to open, the device code, what it waits for). */
    fun show(line: String)

    /** One line about a failed step the flow retries (a wrong two-factor code). */
    fun warn(line: String)

    /** Opens [url] in the user's browser, best effort: the flow shows the URL as well. */
    fun openBrowser(url: String)

    /** One line typed after [prompt], or null when there is no input. */
    fun readLine(prompt: String): String?

    /** A secret typed after [prompt] without echo, or null when there is no input. The caller zeroes it. */
    fun readSecret(prompt: String): CharArray?
}
