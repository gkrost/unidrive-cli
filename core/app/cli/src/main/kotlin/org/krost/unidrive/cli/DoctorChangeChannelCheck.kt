package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * gkrost/unidrive-cli#1300: doctor's line for the provider's remote-change push channel. The reading is the
 * running daemon's `daemon.status` `notifications` member (see [runningDaemonStatusReply]) — read-only, no
 * provider call, nothing retried by it. Null says nothing: no daemon, a provider without a channel
 * (`unsupported`), or a channel that is up (`connected`, `connecting`). Every `off` state gets the line — a
 * client the endpoint stopped for the process, the default (`INTERNXT_NOTIFICATIONS` not set to `on`), a
 * signed-out profile, a channel never asked for: `daemon.status` cannot tell them apart without new IPC
 * surface, and the line is true of all of them: changes arrive by the timed walk only. OK severity: the
 * poll is the designed safety net, not a failure.
 */
internal fun changeChannelCheck(statusReply: String?): DoctorCommand.CheckResult? {
    val root = statusReply?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
    val notifications = root?.get("notifications") as? JsonObject
    val state = (notifications?.get("state") as? JsonPrimitive)?.takeIf { it.isString }?.content
    return when (state) {
        "off" ->
            DoctorCommand.CheckResult(
                "change-channel",
                DoctorCommand.Severity.OK,
                "change channel is off — changes arrive by the timed walk (the poll) only",
                emptyList(),
            )
        else -> null
    }
}
