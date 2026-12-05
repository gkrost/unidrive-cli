package org.krost.unidrive.auth

/**
 * What may be logged about a failed decode of a credential or token payload. kotlinx's decode exceptions quote
 * the JSON text they choked on, which for these payloads is the secret; only the exception's class and, for a
 * missing field, the absent field names are safe.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class) // MissingFieldException names the absent fields
public fun describeDecodeError(e: kotlinx.serialization.SerializationException): String =
    (e as? kotlinx.serialization.MissingFieldException)
        ?.missingFields
        ?.takeIf { it.isNotEmpty() }
        ?.joinToString(prefix = "missing fields ", separator = ", ")
        ?: e.javaClass.simpleName
