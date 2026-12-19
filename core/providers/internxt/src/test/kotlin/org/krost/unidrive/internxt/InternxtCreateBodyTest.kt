package org.krost.unidrive.internxt

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #1440 item 1: the file and folder creates send the plain name, as the official Internxt CLI and SDK do
 * (they send only plainName on POST /files and POST /folders), and no encrypted `name`: deriving the name's
 * key cost 12-29 % of the upload phase's Java samples, for a field the server does not need. The rest of
 * each create body stays as it was.
 */
class InternxtCreateBodyTest {
    private val jsonHeaders = headersOf("Content-Type", "application/json")

    private fun bodyOf(content: io.ktor.http.content.OutgoingContent): JsonObject {
        val text =
            when (val b = content) {
                is io.ktor.http.content.TextContent -> b.text
                is io.ktor.http.content.ByteArrayContent -> String(b.bytes(), Charsets.UTF_8)
                else -> error("unexpected request body: $b")
            }
        return Json.parseToJsonElement(text).jsonObject
    }

    private fun newService(engine: MockEngine): InternxtApiService =
        InternxtApiService(
            InternxtConfig(credentialProtector = null),
            credentialsProvider = { _, _ ->
                org.krost.unidrive.internxt.model.InternxtCredentials(
                    jwt = "test-jwt",
                    mnemonic = "test-mnemonic",
                    rootFolderId = "test-root",
                    email = "test@example.invalid",
                )
            },
            httpClient = HttpClient(engine),
        )

    @Test
    fun `a file create body carries the plain name and no encrypted name field`() =
        runTest {
            val bodies = CopyOnWriteArrayList<JsonObject>()
            val engine =
                MockEngine { request ->
                    bodies += bodyOf(request.body)
                    respond(
                        """{"uuid":"file-uuid-1","plainName":"notes","type":"txt","size":"64","bucket":"6928426c1a2316b856c9ab81","fileId":"bucket-entry-1","status":"EXISTS"}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
            val service = newService(engine)
            try {
                service.createFile(
                    bucket = "6928426c1a2316b856c9ab81",
                    folderUuid = "folder-uuid-1",
                    plainName = "notes",
                    size = 64L,
                    type = "txt",
                    fileId = "bucket-entry-1",
                    modificationTime = java.time.Instant.parse("2026-12-18T10:00:00Z"),
                )

                assertEquals(1, bodies.size)
                val body = bodies.single()
                assertTrue("name" !in body, "POST /files must not carry the encrypted name field")
                assertEquals("notes", body["plainName"]?.jsonPrimitive?.content)
                // Nothing else on the wire changes: the body stays exactly the create the server reads.
                assertEquals(
                    setOf("bucket", "folderUuid", "plainName", "size", "encryptVersion", "type", "fileId", "modificationTime"),
                    body.keys,
                )
                assertEquals("6928426c1a2316b856c9ab81", body["bucket"]?.jsonPrimitive?.content)
                assertEquals("folder-uuid-1", body["folderUuid"]?.jsonPrimitive?.content)
                assertEquals("64", body["size"]?.jsonPrimitive?.content)
                assertEquals("03-aes", body["encryptVersion"]?.jsonPrimitive?.content)
                assertEquals("txt", body["type"]?.jsonPrimitive?.content)
                assertEquals("bucket-entry-1", body["fileId"]?.jsonPrimitive?.content)
                assertEquals("2026-12-18T10:00:00Z", body["modificationTime"]?.jsonPrimitive?.content)
            } finally {
                service.close()
            }
        }

    @Test
    fun `a single folder create body carries the plain name and no encrypted name field`() =
        runTest {
            val bodies = CopyOnWriteArrayList<JsonObject>()
            val engine =
                MockEngine { request ->
                    bodies += bodyOf(request.body)
                    respond(
                        """{"uuid":"folder-uuid-new","plainName":"docs"}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
            val service = newService(engine)
            try {
                val folder = service.createFolder("parent-folder-uuid", "docs")

                assertEquals("folder-uuid-new", folder.uuid)
                assertEquals(1, bodies.size)
                val body = bodies.single()
                assertTrue("name" !in body, "POST /folders must not carry the encrypted name field")
                assertEquals(setOf("parentFolderUuid", "plainName"), body.keys)
                assertEquals("parent-folder-uuid", body["parentFolderUuid"]?.jsonPrimitive?.content)
                assertEquals("docs", body["plainName"]?.jsonPrimitive?.content)
            } finally {
                service.close()
            }
        }

    @Test
    fun `a bulk folder create carries plain names only, no encrypted name per item`() =
        runTest {
            val bodies = CopyOnWriteArrayList<JsonObject>()
            val engine =
                MockEngine { request ->
                    bodies += bodyOf(request.body)
                    respond(
                        """{"result":[{"uuid":"folder-uuid-a","plainName":"alpha"},{"uuid":"folder-uuid-b","plainName":"beta"}]}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
            val service = newService(engine)
            try {
                val folders = service.createFoldersBatch("parent-folder-uuid", listOf("alpha", "beta"))

                assertEquals(listOf("folder-uuid-a", "folder-uuid-b"), folders.map { it.uuid })
                assertEquals(1, bodies.size)
                val body = bodies.single()
                assertEquals("parent-folder-uuid", body["parentFolderUuid"]?.jsonPrimitive?.content)
                val items = body["folders"]?.jsonArray ?: error("the bulk body has no folders array: $body")
                assertEquals(2, items.size)
                items.forEachIndexed { i, item ->
                    val o = item.jsonObject
                    assertTrue("name" !in o, "bulk folder item $i must not carry the encrypted name field")
                    assertEquals(setOf("plainName"), o.keys)
                }
                assertEquals("alpha", items[0].jsonObject["plainName"]?.jsonPrimitive?.content)
                assertEquals("beta", items[1].jsonObject["plainName"]?.jsonPrimitive?.content)
            } finally {
                service.close()
            }
        }
}
