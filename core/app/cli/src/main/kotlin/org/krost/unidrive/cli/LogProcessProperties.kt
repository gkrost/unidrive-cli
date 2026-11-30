package org.krost.unidrive.cli

import ch.qos.logback.classic.LoggerContext
import org.slf4j.LoggerFactory

/**
 * gkrost/unidrive-cli#1121: the `build` and `profile` of a process are logback context properties, printed by
 * `%property{...}` in every log pattern. They never change within a process, so they need no per-coroutine MDC copy, and a
 * line written by any thread (inside a coroutine or not) carries them. A process without logback is left alone.
 */
internal fun stampLogProperty(
    key: String,
    value: String,
    context: LoggerContext? = LoggerFactory.getILoggerFactory() as? LoggerContext,
) {
    context?.putProperty(key, value)
}

/** The log properties of a daemon: its build and its profile. */
internal fun stampDaemonLog(
    profileName: String,
    context: LoggerContext? = LoggerFactory.getILoggerFactory() as? LoggerContext,
) {
    stampLogProperty("build", BuildInfo.COMMIT, context)
    stampLogProperty("profile", profileName, context)
}
