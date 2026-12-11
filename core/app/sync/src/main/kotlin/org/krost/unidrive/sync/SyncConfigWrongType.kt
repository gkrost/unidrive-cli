package org.krost.unidrive.sync

import com.akuleshov7.ktoml.exceptions.TomlDecodingException

// The whole text of the IllegalTypeException ktoml 0.7.1 raises for a value of the wrong type for its key. The class is
// internal and carries no fields: line, key, value and type exist in the text only. matchEntire keeps every other
// decode failure out. The value is greedy under a fixed tail, so the type read is always the last one named, the
// decoder's own, whatever the value says.
private val wrongTypeText =
    Regex(
        """Line (\d+): Cannot decode the key \[(.*?)] with the value \[(.*)] and with the provided type \[(.*)]\. """ +
            "Please check the type in your Serializable class or it's nullability",
    )

/**
 * The house wording (gkrost/unidrive-cli#1456) for a value of the wrong type for its key, or null for any other
 * failure, which keeps ktoml's own message: that text is written for the developer of the class and names no file.
 * The type the key takes is read from the Java class name in ktoml's text; a type that has no words here keeps
 * ktoml's message too.
 */
internal fun wrongTypeMessage(
    source: String,
    e: Exception,
): String? {
    if (e !is TomlDecodingException) return null
    val matched = wrongTypeText.matchEntire(e.message.orEmpty()) ?: return null
    val (line, key, value) = matched.destructured
    val type = matched.groupValues[4]
    val (wanted, example) =
        when (type.substringAfterLast('.').substringBefore(' ')) {
            "Integer", "Long" -> "a whole number" to "1"
            "Boolean" -> "true or false" to "true"
            "Double", "Float" -> "a number" to "1.0"
            "String" -> "text" to "\"text\""
            else -> return null
        }
    return "$source line $line: the key '$key' must be $wanted (e.g. $key = $example); " +
        "the file gives '$value', which does not fit. docs/config-schema/config.schema.json lists every key with the type it takes."
}
