package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * How [BuildInfo] is reported: the `--version` line, the build line of `doctor` and the `engine_build_time_ms`
 * field of `daemon.status`. The channel and the commit are information, not proof: a fork sets them as it likes,
 * and only the release signature proves a build. An instant that is missing or unparseable is reported as
 * unknown (no suffix, null), never as a made-up date.
 */
object BuildInfoReport {
    /** The channel of every build that the release workflow did not mark. */
    const val UNOFFICIAL_CHANNEL = "unofficial build from source"

    /** `unidrive <version>[+<commit>] (<channel>, <commit>[, built <ISO-8601 UTC>])`; no `built` part when the instant is unknown. */
    fun versionLine(
        versionString: String,
        buildInstant: String,
        channel: String,
        commit: String,
    ): String =
        "unidrive $versionString (" + channel + ", " + commit +
            (if (buildTimeMs(buildInstant) == null) "" else ", built $buildInstant") + ")"

    /** Epoch milliseconds (UTC) of [buildInstant], or null when it is not an ISO-8601 instant. */
    fun buildTimeMs(buildInstant: String): Long? =
        try {
            Instant.parse(buildInstant).toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }

    fun versionLine(): String =
        versionLine(
            BuildInfo.versionString(),
            BuildInfo.BUILD_INSTANT,
            BuildInfo.CHANNEL,
            BuildInfo.COMMIT + if (BuildInfo.DIRTY) "-dirty" else "",
        )

    /** The `build` object of `doctor --json`: the version string, the channel and the commit. */
    fun json(): JsonObject =
        buildJsonObject {
            put("version", JsonPrimitive(BuildInfo.versionString()))
            put("channel", JsonPrimitive(BuildInfo.CHANNEL))
            put("commit", JsonPrimitive(BuildInfo.COMMIT))
        }

    fun buildTimeMs(): Long? = buildTimeMs(BuildInfo.BUILD_INSTANT)
}
