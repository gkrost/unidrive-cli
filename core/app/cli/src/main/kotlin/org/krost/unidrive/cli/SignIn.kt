package org.krost.unidrive.cli

import org.krost.unidrive.AuthRequiredException
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.NotSignedInException
import org.krost.unidrive.SignInConsole
import org.krost.unidrive.authenticateAndLog
import org.krost.unidrive.signInAndLog
import org.slf4j.LoggerFactory

// The logger of the post-auth line (AuthenticateAndLog.kt): the refusal and the outcome of one sign-in are one trail.
private val log = LoggerFactory.getLogger("org.krost.unidrive.Auth")

/**
 * gkrost/unidrive-cli#267: a CLI command's authentication. The provider authenticates with what is stored; when nothing
 * usable is, the CLI signs in through [console] (the terminal: the browser, the device code, Internxt's prompts), as
 * `authenticate()` itself did before it became non-interactive. The daemon and `status` never come here.
 */
internal suspend fun CloudProvider.authenticateOrSignIn(console: SignInConsole = TerminalSignInConsole) {
    try {
        authenticateAndLog()
    } catch (e: NotSignedInException) {
        signInAfter(e, console)
    } catch (e: AuthRequiredException) {
        signInAfter(e, console)
    }
}

/** The sign-in that answers [refusal]; the refusal itself goes to the debug log, so the log says why a sign-in ran. */
private suspend fun CloudProvider.signInAfter(
    refusal: AuthenticationException,
    console: SignInConsole,
) {
    log.debug("Auth: {} has no usable stored sign-in ({}); signing in", id, refusal.message)
    signInAndLog(console)
}
