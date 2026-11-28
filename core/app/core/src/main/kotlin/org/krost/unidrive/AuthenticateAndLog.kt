package org.krost.unidrive

import org.slf4j.LoggerFactory

/**
 * UD-752: shared post-authenticate debug log. The engine, the CLI and the MCP wrapper call it, so every
 * provider gets one post-auth line without emitting it itself.
 *
 * Production callers that previously did `provider.authenticate()` should
 * call this instead. Tests and integration tests can keep calling
 * `authenticate()` directly — the log is purely diagnostic.
 */
private val authLog = LoggerFactory.getLogger("org.krost.unidrive.Auth")

suspend fun CloudProvider.authenticateAndLog() {
    authenticate()
    logAuthOutcome("initialize")
}

/**
 * [CloudProvider.signIn] with the post-auth line of [authenticateAndLog]: the review of gkrost/unidrive-cli#1070 found that
 * a CLI sign-in wrote none, because the CLI calls [CloudProvider.signIn] only after [authenticateAndLog] has thrown.
 */
suspend fun CloudProvider.signInAndLog(console: SignInConsole) = signInAndLog { signIn(console) }

/** Runs a provider-specific sign-in flow with the same post-auth line as [CloudProvider.signIn]. */
suspend fun CloudProvider.signInAndLog(signIn: suspend () -> Unit) {
    signIn()
    logAuthOutcome("sign-in")
}

private fun CloudProvider.logAuthOutcome(after: String) {
    if (isAuthenticated) {
        authLog.debug("Auth: {} authenticated", id)
    } else {
        authLog.warn("Auth: {} not authenticated after {}", id, after)
    }
}
