package org.krost.unidrive.sync

import com.akuleshov7.ktoml.Toml
import com.akuleshov7.ktoml.TomlInputConfig
import com.akuleshov7.ktoml.exceptions.TomlDecodingException
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1456: a config key whose value has the wrong TOML type (a quoted number where the key takes a
 * whole number, a word where it takes true or false) fails in the house wording of the invalid escape
 * ([SyncConfigBackslashTest]): file, line, key, the type the key takes and the fix. ktoml's own text is written for
 * the developer of the class and names no file. The tests drive the real ktoml reader, no mock: a ktoml upgrade that
 * rewords its exception turns them red instead of silencing the message.
 */
class SyncConfigWrongTypeTest {
    private fun config(keyValue: String): String =
        """
        |[providers.my_drive]
        |type = "localfs"
        |$keyValue
        """.trimMargin()

    // The reader [decodeRawSyncConfig] uses, to ask ktoml for its own failure.
    private val ktoml = Toml(inputConfig = TomlInputConfig(ignoreUnknownNames = true))

    // A type the config has no key for, so the wording of its type name is still driven through the real decoder.
    @Serializable
    private data class Probe(
        val number: Double? = null,
        val letter: Char? = null,
    )

    private fun ktomlFailure(text: String): Exception = assertFailsWith<Exception> { ktoml.decodeFromString(Probe.serializer(), text) }

    private val pointer = "docs/config-schema/config.schema.json lists every key with the type it takes."

    private fun house(
        line: Int,
        key: String,
        wanted: String,
        example: String,
        given: String,
        source: String = "config.toml",
    ): String = "$source line $line: the key '$key' must be $wanted (e.g. $key = $example); " +
        "the file gives '$given', which does not fit. $pointer"

    @Test
    fun `a quoted number for a whole-number key fails naming file line key wanted type and value`() {
        val e =
            assertFailsWith<IllegalArgumentException> {
                SyncConfig.parseRaw(config("""xtra_name_encryption_acknowledged = "1""""))
            }
        assertEquals(IllegalArgumentException::class, e::class, "the class of the escape case, not the one that exits 78")
        assertEquals(house(3, "xtra_name_encryption_acknowledged", "a whole number", "1", "1"), e.message)
        assertIs<TomlDecodingException>(e.cause, "ktoml's failure stays the cause")
    }

    @Test
    fun `a key that takes a Long is called a whole number too`() {
        val e = assertFailsWith<IllegalArgumentException> { SyncConfig.parseRaw(config("""hydration_cache_max_bytes = "1073741824"""")) }
        assertEquals(house(3, "hydration_cache_max_bytes", "a whole number", "1", "1073741824"), e.message)
    }

    @Test
    fun `a quoted word for a boolean key fails the same way`() {
        val e = assertFailsWith<IllegalArgumentException> { SyncConfig.parseRaw(config("""webhook = "yes"""")) }
        assertEquals(house(3, "webhook", "true or false", "true", "yes"), e.message)
    }

    @Test
    fun `a boolean given to a text key fails the same way`() {
        val e = assertFailsWith<IllegalArgumentException> { SyncConfig.parseRaw(config("""label = true""")) }
        assertEquals(house(3, "label", "text", "\"text\"", "true"), e.message)
    }

    @Test
    fun `a list given to a key that takes one value is worded the same way`() {
        val e = assertFailsWith<IllegalArgumentException> { SyncConfig.parseRaw(config("""region = ["eu-central-1"]""")) }
        val msg = e.message.orEmpty()
        // ktoml renders a list by its element objects, so the quoted value is not pinned; the frame around it is.
        assertTrue(
            msg.startsWith("""config.toml line 3: the key 'region' must be text (e.g. region = "text"); the file gives '["""),
            msg,
        )
        assertTrue(msg.endsWith("]', which does not fit. $pointer"), msg)
    }

    @Test
    fun `a key that takes a number with a decimal point is called a number`() {
        assertEquals(house(1, "number", "a number", "1.0", "1.5"), wrongTypeMessage("config.toml", ktomlFailure("""number = "1.5"""")))
    }

    @Test
    fun `the wanted type is read from the end of ktoml's text, so a value cannot change it`() {
        val ktomlWords =
            "] and with the provided type [class java.lang.Integer (Kotlin reflection is not available)]. " +
                "Please check the type in your Serializable class or it's nullability"
        val e = assertFailsWith<IllegalArgumentException> { SyncConfig.parseRaw(config("""webhook = "$ktomlWords"""")) }
        assertEquals(house(3, "webhook", "true or false", "true", ktomlWords), e.message)
    }

    @Test
    fun `load names the config file by its path`() {
        val dir = TestScratch.directory("unidrive-config-wrong-type")
        try {
            val file = dir.resolve("config.toml")
            Files.writeString(file, config("""webhook = "yes""""))
            val e = assertFailsWith<IllegalArgumentException> { SyncConfig.load(file) }
            assertEquals(house(3, "webhook", "true or false", "true", "yes", file.toString()), e.message)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a correctly typed value still parses`() {
        val raw =
            SyncConfig.parseRaw(
                config(
                    """xtra_name_encryption_acknowledged = 1
                    |hydration_cache_max_bytes = 1073741824
                    |webhook = true
                    |label = "Work"
                    """,
                ),
            )
        val provider = raw.providers["my_drive"] ?: error("the profile must be read")
        assertEquals(1, provider.xtra_name_encryption_acknowledged)
        assertEquals(1073741824L, provider.hydration_cache_max_bytes)
        assertEquals(true, provider.webhook)
        assertEquals("Work", provider.label)
    }

    @Test
    fun `a decode failure that is not a wrong type keeps ktoml's message and class`() {
        val others =
            listOf(
                "an unterminated string" to "[general]\nlog_file = \"unterminated\n",
                "a whole number too large for the key" to "[general]\npoll_interval = 99999999999\n",
                "a number given to a text key" to "[providers.p]\nregion = 12\n",
                "a decimal given to a whole-number key" to "[general]\npoll_interval = 1.5\n",
                "one value given to a list key" to "[providers.p]\nexclude_patterns = \"/x/**\"\n",
                "a missing equals sign" to "[general]\nlog_file \"x\"\n",
            )
        for ((what, content) in others) {
                val own = assertFailsWith<TomlDecodingException> { ktoml.decodeFromString(RawSyncConfig.serializer(), content) }
            assertTrue("Cannot decode the key" !in own.message.orEmpty(), "$what must not be the wrong-type shape")
            val e = assertFailsWith<TomlDecodingException> { SyncConfig.parseRaw(content) }
            assertEquals(own::class, e::class, what)
            assertEquals(own.message, e.message, what)
        }
    }

    @Test
    fun `a key of a type the house wording has no words for keeps ktoml's message`() {
        val own = ktomlFailure("""letter = true""")
        assertTrue(own.message.orEmpty().startsWith("Line 1: Cannot decode the key [letter]"), own.message.toString())
        assertNull(wrongTypeMessage("config.toml", own))
    }

    @Test
    fun `the schema the message points to lists every config key with a type`() {
        val schemaPath =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .map { it.resolve("docs/config-schema/config.schema.json") }
                .first { Files.exists(it) }
        val properties = Json.parseToJsonElement(Files.readString(schemaPath)).jsonObject["properties"]!!.jsonObject
        // A [providers.<name>] key sits under "additionalProperties" of the providers entry.
        val entriesOf =
            listOf(
                "general" to properties["general"]!!.jsonObject["properties"]!!.jsonObject,
                "providers" to properties["providers"]!!.jsonObject["additionalProperties"]!!.jsonObject["properties"]!!.jsonObject,
            )
        val keysOf =
            listOf(
                "general" to RawGeneral.serializer().descriptor.elementNames,
                "providers" to RawProvider.serializer().descriptor.elementNames,
            )
        for ((section, keys) in keysOf) {
            val entries = entriesOf.first { it.first == section }.second
            for (key in keys) {
                val entry = entries[key]?.jsonObject
                assertTrue(entry != null, "$section.$key is not in the schema")
                assertTrue("type" in entry || "oneOf" in entry, "$section.$key has no type in the schema")
            }
        }
    }
}
