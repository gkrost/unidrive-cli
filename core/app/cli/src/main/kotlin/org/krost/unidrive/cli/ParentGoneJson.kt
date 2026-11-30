package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.hydration.ParentGoneUploads

/** The `daemon.status` capability that says `uploads.parent_gone` names the uploads whose cloud folder is gone (gkrost/unidrive-cli#1104). */
internal const val PARENT_GONE_CAPABILITY = "uploads.parent_gone"

/** `uploads.parent_gone`: `{count, folders:[{path, count}]}`, the top folders only; the caller leaves it out while [ParentGoneUploads.count] is 0. */
internal fun ParentGoneUploads.toJson(): JsonObject =
    buildJsonObject {
        put("count", count)
        put(
            "folders",
            buildJsonArray {
                for (f in folders) add(buildJsonObject { put("path", f.path); put("count", f.count) })
            },
        )
    }
