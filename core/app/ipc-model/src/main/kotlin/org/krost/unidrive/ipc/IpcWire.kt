package org.krost.unidrive.ipc

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.krost.unidrive.io.ndjsonLine

/**
 * The encoder of the typed IPC lines (gkrost/unidrive-cli#266). Its rules reproduce the hand-built wire byte for byte:
 *
 * - Fields are written in the order the class declares them.
 * - A property declared WITHOUT a default is always written; a null value is written as `null` (hydration.locate's `path`
 *   of a listed item no row holds, a list entry's `remote_id`).
 * - A property declared WITH a default is written only when its value differs from the default. This is the additive
 *   omission of the contract: `= null` leaves out an optional field that is absent, `= false` a flag that is off, so a
 *   reply that does not use a newer field is the line an older client always read.
 * - A field that must be written although it holds its default (the constant `ok` of a reply) says so with `@EncodeDefault`.
 * - A reader ignores a member it does not know (`ignoreUnknownKeys`): the contract is additive, so an older typed reader
 *   still reads a reply that carries a newer field (the `not_empty` refusal's `reason` and `child`, a new entry member).
 * - Strings are escaped as [org.krost.unidrive.io.ndjsonString] escapes them: what JSON requires, plus NEL, LINE SEPARATOR
 *   and PARAGRAPH SEPARATOR, so no value can split or end a line.
 */
object IpcWire {
    val json: Json =
        Json {
            encodeDefaults = false
            explicitNulls = true
            ignoreUnknownKeys = true
            prettyPrint = false
        }

    /** [value] as one wire line, without the line break. */
    fun <T> encode(
        serializer: KSerializer<T>,
        value: T,
    ): String = ndjsonLine(json.encodeToString(serializer, value))
}

/** A typed reply: [encode] is its wire line. */
interface IpcLine {
    fun encode(): String
}
