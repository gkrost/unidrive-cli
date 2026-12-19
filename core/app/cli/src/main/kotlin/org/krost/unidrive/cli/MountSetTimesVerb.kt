package org.krost.unidrive.cli

import org.krost.unidrive.engine.ScopeWriteGate
import org.krost.unidrive.hydration.MountSetTimes
import org.krost.unidrive.ipc.ErrorReply
import org.krost.unidrive.ipc.IpcErrorTokens
import org.krost.unidrive.sync.IpcServer

/** The `daemon.status` capability that says the daemon answers `hydration.set_times` and its provider changes a time in place (#968). */
internal const val SET_TIMES_CAPABILITY = "hydration.set_times"

/**
 * #968: registers `hydration.set_times` ([MountSetTimes]). A mirror daemon (no [setTimes]) answers `wrong_mode`, as it answers
 * every hydration verb. Answers the capabilities to list: [SET_TIMES_CAPABILITY] where the provider changes a time in place;
 * elsewhere the verb answers `unsupported` and the capability is absent, so a client need not ask.
 */
internal fun registerSetTimesVerb(
    server: IpcServer,
    setTimes: MountSetTimes?,
    gate: ScopeWriteGate,
): List<String> {
    val wrongMode = ErrorReply(error = IpcErrorTokens.WrongMode.token).encode()
    // It writes a row: held across a scope change (#860), as the hydration verbs that write rows are.
    server.registerHandler(MountSetTimes.VERB) { _, json -> setTimes?.let { gate.write { it.handle(json) } } ?: wrongMode }
    return if (setTimes?.supported == true) listOf(SET_TIMES_CAPABILITY) else emptyList()
}
