package org.krost.unidrive.ipc

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

    /**
     * gkrost/unidrive-cli#1332: the registry check of the encode site. With JVM assertions on (every Gradle test task;
     * never the shipped daemon, whose start scripts do not pass `-ea`), every line [encode] writes whose `error` is a
     * string carries a token of [IpcErrorTokens], or the encode throws an [AssertionError] and the test that produced the
     * line fails. The check sees the value, not the source: a token passed through a constant, a helper or another
     * module's error type is checked as well as a literal.
     */
    private val checkErrorTokens: Boolean = IpcWire::class.java.desiredAssertionStatus()

    /** [value] as one wire line, without the line break. */
    fun <T> encode(
        serializer: KSerializer<T>,
        value: T,
    ): String = checked(ndjsonLine(json.encodeToString(serializer, value)))

    /**
     * [encode] without the registry check, for [CompletedEvent] alone: its failure `error` still carries the engine's own
     * text (the redacted provider text, or `unknown`), not a token; making it one is the open events slice of
     * gkrost/unidrive-cli#266. Every other line goes through [encode].
     */
    fun <T> encodeWithFreeTextError(
        serializer: KSerializer<T>,
        value: T,
    ): String = ndjsonLine(json.encodeToString(serializer, value))

    /** [line], after the registry check of [encode]: for a line a typed model rendered but [encode] did not write. */
    fun checked(line: String): String {
        if (checkErrorTokens) {
            unregisteredError(line)?.let { throw AssertionError("wire error \"$it\" is not a token of IpcErrorTokens: $line") }
        }
        return line
    }

    /**
     * The top-level `error` of [line] when it is a string whose token [registered] does not know, otherwise null. A
     * boolean `error` (a hydration.list entry's flag) is no token.
     */
    fun unregisteredError(
        line: String,
        registered: (String) -> Boolean = { IpcErrorTokens.ofWireError(it) != null },
    ): String? {
        if ("\"error\"" !in line) return null
        val error = (runCatching { json.parseToJsonElement(line) }.getOrNull() as? JsonObject)?.get("error") as? JsonPrimitive ?: return null
        return error.content.takeIf { error.isString && !registered(it) }
    }
}

/** A typed reply: [encode] is its wire line. */
interface IpcLine {
    fun encode(): String
}
