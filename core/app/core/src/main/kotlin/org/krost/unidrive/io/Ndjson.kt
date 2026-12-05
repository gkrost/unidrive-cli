package org.krost.unidrive.io

import kotlinx.serialization.json.JsonPrimitive

/**
 * [s] as one JSON string literal, quotes included: the one escaper for hand-built lines of the IPC socket. kotlinx
 * escapes what JSON requires; NEL (U+0085), LINE SEPARATOR (U+2028) and PARAGRAPH SEPARATOR (U+2029) are escaped
 * as well, since some line readers end a line at them although JSON allows them raw. So a value (a file name, an
 * exception message) can never split an NDJSON line. Use it instead of `JsonPrimitive(s).toString()`.
 */
public fun ndjsonString(s: String): String = ndjsonLine(JsonPrimitive(s).toString())

/** Escapes the extra Unicode line breaks in an already serialized single-line JSON value. */
public fun ndjsonLine(quoted: String): String {
    if (quoted.none { it in EXTRA_LINE_BREAKS }) return quoted
    val sb = StringBuilder(quoted.length + 10)
    for (c in quoted) {
        if (c in EXTRA_LINE_BREAKS) {
            sb.append('\\').append('u').append(Integer.toHexString(c.code).padStart(4, '0'))
        } else {
            sb.append(c)
        }
    }
    return sb.toString()
}

private val EXTRA_LINE_BREAKS = charArrayOf('\u0085', '\u2028', '\u2029')
