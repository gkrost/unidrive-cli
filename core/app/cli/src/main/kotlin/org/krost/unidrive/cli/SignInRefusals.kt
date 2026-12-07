package org.krost.unidrive.cli

import org.krost.unidrive.ipc.ErrorReply

internal const val NOT_ONE_OBJECT = "the request is not one JSON object"

/**
 * A sign-in step's refusal as the daemon's reply line: the token and its message. The sign-in steps raise no
 * [LifecycleError.details], so none is carried.
 */
internal fun refusalOf(e: LifecycleError): String = ErrorReply(error = e.token, message = e.message ?: e.token).encode()
