package org.krost.unidrive.cli

import org.krost.unidrive.io.ndjsonLine
import org.krost.unidrive.ipc.ErrorReply
import org.krost.unidrive.ipc.IpcWire

internal const val NOT_ONE_OBJECT = "the request is not one JSON object"

/** A sign-in refusal uses the same fields as the CLI's JSON refusal. */
internal fun refusalOf(e: LifecycleError): String =
    if (e.details.isEmpty()) ErrorReply(error = e.token, message = e.message ?: e.token).encode()
    else IpcWire.checked(ndjsonLine(lifecycleErrorJson(e).toString()))
