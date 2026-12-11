package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1453: Graph answers the children URL of a file with HTTP 422 and the error code `notSupported`,
 * not with a not-found. The service keeps that code nowhere but the message text, and that text is what the engine's
 * `RemoteErrors.isNotAFolder` reads: the CLI's `ls --live <file>` falls through to a metadata probe on it. This test
 * pins the channel between the two; if it is loosened, `ls --live <file>` on OneDrive fails with the raw 422 again.
 */
class GraphChildrenOfAFileTest {
    private val notAFolderBody =
        """{"error":{"code":"notSupported",""" +
            """"message":"Children cannot be listed from an item that is not a folder. To get details on an item use the GET method on the item itself","innerError":{}}}"""

    @Test
    fun `a 422 answer to a children request reaches the caller with the status and the code token in the message`() =
        runTest {
            val engine =
                MockEngine {
                    respond(
                        content = notAFolderBody,
                        status = HttpStatusCode.UnprocessableEntity,
                        headers = headersOf("Content-Type" to listOf("application/json"), "request-id" to listOf("REQ-1")),
                    )
                }
            val service = GraphApiService(config = OneDriveConfig(), httpClient = HttpClient(engine), tokenProvider = { _, _ -> "token" })
            val failure = assertFailsWith<GraphApiException> { service.listChildren("/folder/file.bin") }
            service.close()

            assertEquals(422, failure.httpStatus, "the status is on the exception, machine-readable")
            assertTrue(failure.message.orEmpty().contains("\"code\":\"notSupported\""), "the Graph code rides in the message: ${failure.message}")
        }
}
