package org.krost.unidrive.ipc

import org.krost.unidrive.io.ndjsonString
import kotlin.test.Test
import kotlin.test.assertEquals

/** gkrost/unidrive-cli#266: the encoding rules of [IpcWire], one test per rule. */
class OmissionRulesTest {
    private fun entry(
        remoteId: String? = "rid",
        contentId: String? = null,
        excluded: Boolean = false,
    ) = ListEntry(
        path = "/a", size = 1, mtimeMs = 2, hydrated = false, folder = false, remoteModifiedMs = null, remoteId = remoteId,
        etag = null, contentId = contentId, pendingUpload = false, error = false, excluded = excluded,
    )

    @Test
    fun a_property_with_a_default_is_omitted_while_it_holds_the_default() {
        assertEquals(
            """{"path":"/a","size":1,"mtime_ms":2,"hydrated":false,"folder":false,"remote_modified_ms":null,"remote_id":"rid","etag":null,"pending_upload":false,"error":false}""",
            entry().encode(),
        )
        assertEquals("""{"ok":true}""", MkdirReply().encode())
        assertEquals("""{"remote_id":"r","state":"trashed"}""", IpcWire.encode(LocateItem.Trashed.serializer(), LocateItem.Trashed(remoteId = "r")))
    }

    @Test
    fun a_property_with_a_default_is_written_once_it_differs() {
        assertEquals(
            """{"path":"/a","size":1,"mtime_ms":2,"hydrated":false,"folder":false,"remote_modified_ms":null,"remote_id":"rid","etag":null,"content_id":"c","pending_upload":false,"error":false,"excluded":true}""",
            entry(contentId = "c", excluded = true).encode(),
        )
        assertEquals("""{"ok":true,"existed":true}""", MkdirReply(existed = true).encode())
    }

    @Test
    fun a_property_without_a_default_is_written_as_null_when_null() {
        assertEquals(
            """{"path":"/a","size":1,"mtime_ms":2,"hydrated":false,"folder":false,"remote_modified_ms":null,"remote_id":null,"etag":null,"pending_upload":false,"error":false}""",
            entry(remoteId = null).encode(),
        )
        assertEquals("""{"remote_id":"r","state":"listed","path":null}""", IpcWire.encode(LocateItem.Listed.serializer(), LocateItem.Listed(remoteId = "r", path = null)))
    }

    @Test
    fun the_constant_ok_is_written_although_it_is_the_default() {
        assertEquals("""{"ok":true}""", OkReply().encode())
        assertEquals("""{"ok":false,"error":"busy"}""", ErrorReply(error = "busy").encode())
    }

    @Test
    fun every_field_is_written_in_declaration_order() {
        val full =
            ListEntry(
                path = "/v/a", size = 3, mtimeMs = 4, hydrated = true, folder = false, remoteModifiedMs = 5, remoteId = "r", etag = "e",
                contentId = "c", pendingUpload = true, error = true, excluded = true, readOnly = true, trashRoot = true, backupsRoot = true,
                blocked = "similar_name", view = "recents", viewTarget = "/a", changedBy = "remote", changedAtMs = 6,
            )
        assertEquals(
            """{"path":"/v/a","size":3,"mtime_ms":4,"hydrated":true,"folder":false,"remote_modified_ms":5,"remote_id":"r","etag":"e",""" +
                """"content_id":"c","pending_upload":true,"error":true,"excluded":true,"read_only":true,"trash_root":true,"backups_root":true,""" +
                """"blocked":"similar_name","view":"recents","view_target":"/a","changed_by":"remote","changed_at_ms":6}""",
            full.encode(),
        )
    }

    @Test
    fun strings_are_escaped_exactly_as_the_hand_built_lines_escape_them() {
        val values = listOf("q\"b\\s/", "ctl\u0000\u0001\u001f\t\n\r", "nel\u0085ls ps ", "Grüße 😀 \u007f", "")
        for (v in values) {
            assertEquals("""{"ok":false,"error":"busy","message":${ndjsonString(v)}}""", ErrorReply(error = "busy", message = v).encode(), "escaping of $v")
        }
    }

    @Test
    fun a_reader_ignores_the_members_it_does_not_know_of_an_extended_refusal() {
        val line = """{"ok":false,"error":"not_empty","reason":"has_children","child":"/a/b"}"""
        assertEquals(ErrorReply(error = "not_empty"), IpcWire.json.decodeFromString(ErrorReply.serializer(), line))
    }

    @Test
    fun a_reader_ignores_the_members_it_does_not_know_of_a_list_entry() {
        val line =
            """{"ok":true,"entry":{"path":"/a","size":1,"mtime_ms":2,"hydrated":false,"folder":false,"remote_modified_ms":null,""" +
                """"remote_id":"rid","etag":null,"future_member":{"x":1},"pending_upload":false,"error":false}}"""
        assertEquals(StatReply(entry = entry()), IpcWire.json.decodeFromString(StatReply.serializer(), line))
    }
}
