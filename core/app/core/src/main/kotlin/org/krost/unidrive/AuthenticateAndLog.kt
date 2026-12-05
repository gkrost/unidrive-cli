package org.krost.unidrive

import org.slf4j.LoggerFactory

// Shared post-authenticate log, so every provider gets one post-auth line without emitting it itself. Purely
// diagnostic: tests may call `authenticate()` directly.
private val authLog = LoggerFactory.getLogger("org.krost.unidrive.Auth")

suspend fun CloudProvider.authenticateAndLog() {
    authenticate()
    logAuthOutcome("initialize")
}

/** [CloudProvider.signIn] with the post-auth line of [authenticateAndLog]: the CLI calls signIn only after [authenticateAndLog] has thrown, so it would write none. */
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
