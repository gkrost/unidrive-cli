package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.RemoteNotAFolderException
import org.krost.unidrive.engine.RemoteErrors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1453, as archive#1256 A did for the not-found signal: Graph answers the children URL of a file with
 * HTTP 422 and the error code `notSupported`. [OneDriveProvider.listChildren], the call the CLI makes, turns that answer
 * into the typed [RemoteNotAFolderException] that the engine's `RemoteErrors.isNotAFolder` reads, on which the CLI's
 * `ls --live <file>` falls through to a metadata probe. Any other 422 code stays Graph's own refusal. If these are
 * loosened, `ls --live <file>` on OneDrive fails with the raw 422 again.
 */
class OneDriveNotAFolderSignalTest {
    private fun graphError(code: String) =
        """{"error":{"code":"$code",""" +
            """"message":"Children cannot be listed from an item that is not a folder. To get details on an item use the GET method on the item itself","innerError":{}}}"""

    /** [OneDriveProvider.listChildren] of a path whose children request Graph answers with [status] and [body]. */
    private suspend inline fun <reified T : Throwable> childrenRefused(
        status: HttpStatusCode = HttpStatusCode.UnprocessableEntity,
        body: String = graphError("notSupported"),
    ): T {
        val engine =
            MockEngine {
                respond(
                    content = body,
                    status = status,
                    headers = headersOf("Content-Type" to listOf("application/json"), "request-id" to listOf("REQ-1")),
                )
            }
        val provider = OneDriveProvider(graphApi = GraphApiService(config = OneDriveConfig(), httpClient = HttpClient(engine), tokenProvider = { _, _ -> "token" }))
        try {
            return assertFailsWith<T> { provider.listChildren("/folder/file.bin") }
        } finally {
            provider.close()
        }
    }

    @Test
    fun `a 422 notSupported answer to a children request reaches the caller as the typed not-a-folder refusal`() =
        runTest {
            val failure = childrenRefused<RemoteNotAFolderException>()

            assertEquals(422, failure.httpStatus, "the provider's own status rides on the exception")
            assertEquals("REQ-1", failure.requestId, "the Graph request id is kept for correlation")
            assertIs<GraphApiException>(failure.cause, "Graph's answer stays the cause")
            assertTrue(RemoteErrors.isNotAFolder(failure), "the engine reads the refusal as not-a-folder")
            assertFalse(RemoteErrors.isNotFound(failure), "the item exists: the refusal is never absence")
        }

    @Test
    fun `a 422 of another code is passed through as Graph's own refusal`() =
        runTest {
            val failure = childrenRefused<GraphApiException>(body = graphError("invalidRequest"))

            assertEquals(422, failure.statusCode)
            assertFalse(RemoteErrors.isNotAFolder(failure))
        }

    @Test
    fun `a notSupported code on another status is passed through as Graph's own refusal`() =
        runTest {
            val failure = childrenRefused<GraphApiException>(status = HttpStatusCode.BadRequest)

            assertEquals(400, failure.statusCode)
            assertFalse(RemoteErrors.isNotAFolder(failure))
        }

    @Test
    fun `a 422 whose body is no Graph error object is passed through as Graph's own refusal`() =
        runTest {
            val failure = childrenRefused<GraphApiException>(body = "notSupported")

            assertFalse(RemoteErrors.isNotAFolder(failure))
        }
}
