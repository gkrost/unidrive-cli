package org.krost.unidrive.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Base64

/**
 * JWT body parsing. Does NOT verify the signature: the API layer does that when the token is used; here the claims
 * only feed display (preferred_username) and proactive refresh (`exp`).
 */
object JwtExtractor {
    private val json = Json { ignoreUnknownKeys = true }

    /** The JWT body (middle segment), or `null` (never throws) for a missing `.`, malformed base64 or non-JSON body. */
    fun decodeBody(jwt: String): JsonObject? {
        val parts = jwt.split(".")
        if (parts.size < 2) return null
        val raw = parts[1]
        val padding = (4 - raw.length % 4) % 4
        val payload =
            try {
                String(
                    Base64
                        .getUrlDecoder()
                        .decode(raw + "=".repeat(padding)),
                )
            } catch (_: IllegalArgumentException) {
                return null
            }
        return try {
            json.parseToJsonElement(payload).jsonObject
        } catch (_: Exception) {
            null
        }
    }

    /** A string-valued claim, or `null` if the JWT is malformed or the claim is absent or not a string. */
    fun extractClaim(
        jwt: String,
        claim: String,
    ): String? = decodeBody(jwt)?.get(claim)?.jsonPrimitive?.contentOrNull

    /** The numeric `exp` claim (Unix seconds), or `null` if absent or unparseable. */
    fun extractExp(jwt: String): Long? = decodeBody(jwt)?.get("exp")?.jsonPrimitive?.longOrNull
}
