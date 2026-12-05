package org.krost.unidrive

import kotlinx.serialization.json.Json

/**
 * The shared `Json` configuration for provider responses: `ignoreUnknownKeys` so a server can add fields without
 * breaking decoding, `isLenient` for the format variations (unquoted keys, say) some upstream APIs emit. A call site
 * that needs different flags (strict mode at a security boundary) declares its own `Json` and says why.
 */
public val UnidriveJson: Json =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
