package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * gkrost/unidrive-cli#1300: doctor's line for the provider's remote-change push channel. The reading is the
 * running daemon's `daemon.status` `notifications` member (see [runningDaemonStatusReply]) — read-only, no
 * provider call, nothing retried by it. Null says nothing: no daemon, a provider without a channel
 * (`unsupported`), or a channel that is up (`connected`, `connecting`). Only an off channel — the client
 * stopped itself for the process, e.g. an endpoint whose TLS identity failed — gets the line: changes arrive
 * by the timed walk only. OK severity: the poll is the designed safety net, not a failure.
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
