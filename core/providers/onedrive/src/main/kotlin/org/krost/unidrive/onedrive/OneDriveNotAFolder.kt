package org.krost.unidrive.onedrive

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.krost.unidrive.RemoteNotAFolderException
import org.krost.unidrive.UnidriveJson

// #1453: Graph answers the children URL of an item that is not a folder with HTTP 422 and the error code `notSupported`.
// The service folds Graph's JSON body into the message ("API error: 422 ... - {...}"); the code is read from the parsed
// error object, never from the sentence beside it. Any other status or code is not this refusal (null).
internal fun GraphApiException.asNotAFolder(path: String): RemoteNotAFolderException? =
    if (statusCode == HTTP_UNPROCESSABLE_ENTITY && graphErrorCode() == GRAPH_NOT_SUPPORTED) {
        RemoteNotAFolderException("Not a folder on OneDrive: $path (HTTP 422 $GRAPH_NOT_SUPPORTED)", this, requestId, statusCode)
    } else {
        null
    }

// The `error.code` of the Graph error object the message carries, or null when it carries none.
private fun GraphApiException.graphErrorCode(): String? {
    val text = message ?: return null
    val start = text.indexOf('{').takeIf { it >= 0 } ?: return null
    val error =
        try {
            UnidriveJson.parseToJsonElement(text.substring(start)).jsonObject["error"] as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    return (error?.get("code") as? JsonPrimitive)?.content
}

private const val HTTP_UNPROCESSABLE_ENTITY = 422
private const val GRAPH_NOT_SUPPORTED = "notSupported"
