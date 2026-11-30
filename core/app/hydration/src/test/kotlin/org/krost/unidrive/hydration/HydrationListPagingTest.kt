package org.krost.unidrive.hydration

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `hydration.list` paging (gkrost/unidrive-cli#445 item 14, [ListPaging]): one named test per invariant of the contract in
 * ipc-write-protocol.md (`hydration.list_paging`). If one of these is removed or loosened, that invariant regresses silently:
 * the corpus pins only fixed transcripts, not the folder changing between pages.
 */
class HydrationListPagingTest {
    private val fake = ScriptedHydration()
    private val handler = HydrationIpcHandler(fake, handleIdRun = "0123456789ab")

    private fun entry(path: String) = ListResult.Entry(path, 1, 1000, isHydrated = false, isFolder = false, remoteId = "r$path")

    private fun folder(vararg names: String) {
        fake.list = ListResult.Ok(names.map { entry("/d/$it") }, complete = true, listedAtMs = 5)
    }

    private fun ask(line: String): JsonObject = runBlocking { Json.parseToJsonElement(handler.handle("c1", line)).jsonObject }

    private fun request(limit: Int?, cursor: String?): String =
        buildString {
            append("""{"verb":"hydration.list","prefix":"/d"""")
            if (limit != null) append(""","limit":$limit""")
            if (cursor != null) append(""","cursor":"$cursor"""")
            append('}')
        }

    private fun paths(reply: JsonObject): List<String> = reply.getValue("entries").jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content }

    private fun cursorOf(reply: JsonObject): String? = reply["next_cursor"]?.jsonPrimitive?.content

    @Test
    fun a_concurrent_create_or_delete_between_pages_neither_skips_nor_duplicates_an_unchanged_row() {
        val unchanged = listOf("b", "d", "h", "j", "l")
        folder("b", "c", "d", "f", "h", "j", "l")
        val seen = mutableListOf<String>()

        val first = ask(request(2, null))
        seen += paths(first)
        assertEquals(listOf("/d/b", "/d/c"), paths(first))

        // Between pages: the page's last row (the cursor's own path) is deleted, a row is created before the cursor and
        // one after it, and a row of the next page is deleted.
        folder("a", "b", "d", "e", "h", "j", "l")
        val second = ask(request(2, cursorOf(first)))
        seen += paths(second)

        // Between pages again, in another order than the listing hands the rows over.
        folder("l", "k", "j", "h", "e", "d", "b", "a", "f")
        var reply = ask(request(2, cursorOf(second)))
        seen += paths(reply)
        while (cursorOf(reply) != null) {
            reply = ask(request(2, cursorOf(reply)))
            seen += paths(reply)
        }

        for (name in unchanged) {
            assertEquals(1, seen.count { it == "/d/$name" }, "unchanged row /d/$name in $seen")
        }
        assertEquals(seen.distinct(), seen, "no row is answered twice")
    }

    @Test
    fun an_unpaged_list_is_byte_identical_to_the_whole_folder_reply() {
        folder("z", "a", "m")
        val whole = serialiseListEntries((fake.list as ListResult.Ok).entries, true, 5)
        assertEquals(whole, runBlocking { handler.handle("c1", """{"verb":"hydration.list","prefix":"/d"}""") })
        // A client whose serializer writes the unset members as null asks the same.
        assertEquals(whole, runBlocking { handler.handle("c1", """{"verb":"hydration.list","prefix":"/d","limit":null,"cursor":null}""") })
        assertTrue("next_cursor" !in whole)
    }

    @Test
    fun an_invalid_cursor_is_refused_with_a_stable_token_before_the_folder_is_listed() {
        folder("a", "b", "c")
        val foreign = cursorOf(runBlocking { Json.parseToJsonElement(handler.handle("c1", """{"verb":"hydration.list","prefix":"/e","limit":1}""")).jsonObject })
        fake.calls.clear()
        for (cursor in listOf("\"not a cursor!\"", "\"\"", "7", "true", "\"$foreign\"", "\"" + ListPaging.encodeCursor("/d", "") + "\"")) {
            val reply = ask("""{"verb":"hydration.list","prefix":"/d","cursor":$cursor}""")
            assertEquals("invalid_cursor", reply.getValue("error").jsonPrimitive.content, "cursor $cursor")
            assertFalse(reply.getValue("ok").jsonPrimitive.content.toBoolean())
        }
        assertTrue(fake.calls.isEmpty(), "a refused cursor lists nothing: ${fake.calls}")
    }

    @Test
    fun a_cursor_names_its_folder_under_any_spelling_of_the_prefix() {
        folder("a", "b", "c")
        val first = ask(request(1, null))
        val sameFolder = ask("""{"verb":"hydration.list","prefix":"/d/","limit":1,"cursor":"${cursorOf(first)}"}""")
        assertEquals(listOf("/d/b"), paths(sameFolder))
    }

    @Test
    fun limit_bounds_are_enforced() {
        folder(*(1..ListPaging.DEFAULT_LIMIT + 5).map { "f%05d".format(it) }.toTypedArray())
        for (limit in listOf("0", "-1", (ListPaging.MAX_LIMIT + 1).toString(), "\"2\"", "1.5", "true")) {
            val reply = ask("""{"verb":"hydration.list","prefix":"/d","limit":$limit}""")
            assertEquals("invalid_limit", reply.getValue("error").jsonPrimitive.content, "limit $limit")
        }
        assertEquals(3, paths(ask(request(3, null))).size)
        assertEquals(ListPaging.DEFAULT_LIMIT + 5, paths(ask(request(ListPaging.MAX_LIMIT, null))).size)
        // A cursor without a limit pages by the default.
        val first = ask(request(1, null))
        assertEquals(ListPaging.DEFAULT_LIMIT, paths(ask(request(null, cursorOf(first)))).size)
    }

    @Test
    fun the_last_page_carries_no_next_cursor_even_when_it_is_full() {
        folder("c", "a", "b")
        val full = ask(request(3, null))
        assertEquals(listOf("/d/a", "/d/b", "/d/c"), paths(full))
        assertNull(full["next_cursor"])
        val first = ask(request(2, null))
        val last = ask(request(2, cursorOf(first)))
        assertEquals(listOf("/d/c"), paths(last))
        assertNull(last["next_cursor"])
        // A page carries the folder's coverage as the whole listing does.
        assertEquals("true", last.getValue("complete").jsonPrimitive.content)
    }
}
