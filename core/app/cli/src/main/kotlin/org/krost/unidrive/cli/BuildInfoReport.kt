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
    /** `unidrive <version> (<channel>[, <commit>][, built <ISO-8601 UTC>])`; the commit only when the version has none, no `built` part when the instant is unknown. */
    fun versionLine(
        versionString: String,
        buildInstant: String,
        channel: String,
        commit: String,
    ): String =
        "unidrive $versionString (" + channel +
            (if (versionString.contains(commit)) "" else ", $commit") +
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
            BuildInfo.COMMIT,
        )

    /**
     * What `--version` prints: the [versionLine] first, unchanged, because readers of `--version` match it by its leading
     * `unidrive <version>`, then the product name on a line of its own, then the [CONTRACT_LEVEL_LINE]. A packager that
     * must refuse an engine below a contract level reads the last one; an engine that prints no such line predates it.
     */
    fun versionLines(): Array<String> = arrayOf(versionLine(), PRODUCT_LINE, CONTRACT_LEVEL_LINE)

    const val PRODUCT_LINE = "${org.krost.unidrive.ProductNames.PRODUCT_NAME} engine"

    /**
     * `IPC contract level <N>`: the number `daemon.status` reports as `contract_level`, readable without a daemon. Both
     * are the one [DaemonRuntime.IPC_CONTRACT_LEVEL] constant, which the compiler inlines, so `--version` loads no daemon class.
     */
    const val CONTRACT_LEVEL_LINE = "IPC contract level ${DaemonRuntime.IPC_CONTRACT_LEVEL}"

    /** The `build` object of `doctor --json`: the version string, the channel, the commit and the IPC contract level. */
    fun json(): JsonObject =
        buildJsonObject {
            put("version", JsonPrimitive(BuildInfo.versionString()))
            put("channel", JsonPrimitive(BuildInfo.CHANNEL))
            put("commit", JsonPrimitive(BuildInfo.COMMIT))
            put("contract_level", JsonPrimitive(DaemonRuntime.IPC_CONTRACT_LEVEL))
        }

    fun buildTimeMs(): Long? = buildTimeMs(BuildInfo.BUILD_INSTANT)
}
