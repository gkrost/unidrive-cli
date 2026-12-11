package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.engine.RemoteErrors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1453, as archive#1256 A did for the not-found signal: Graph answers the children URL of a file with HTTP 422 and
 * the error code `notSupported`, and the service keeps that code nowhere but the message text. These tests pin the
 * signal the engine's `RemoteErrors.isNotAFolder` reads, on which the CLI's `ls --live <file>` falls through to a
 * metadata probe. They go through the provider class, the call the CLI makes: `listChildren` hands Graph's refusal
 * over unchanged, and nothing may rewrap or shorten it, for the classifier reads the exception itself, not its cause.
 * If they are loosened, `ls --live <file>` on OneDrive fails with the raw 422 again.
 */
class OneDriveNotAFolderSignalTest {
    private val notAFolderBody =
        """{"error":{"code":"notSupported",""" +
            """"message":"Children cannot be listed from an item that is not a folder. To get details on an item use the GET method on the item itself","innerError":{}}}"""

    /** Graph's answer above, as the caller of [OneDriveProvider.listChildren] gets it. */
    private suspend fun childrenOfAFileRefused(): GraphApiException {
        val engine =
            MockEngine {
                respond(
                    content = notAFolderBody,
                    status = HttpStatusCode.UnprocessableEntity,
                    headers = headersOf("Content-Type" to listOf("application/json"), "request-id" to listOf("REQ-1")),
                )
            }
        val provider = OneDriveProvider(graphApi = GraphApiService(config = OneDriveConfig(), httpClient = HttpClient(engine), tokenProvider = { _, _ -> "token" }))
        try {
            return assertFailsWith<GraphApiException> { provider.listChildren("/folder/file.bin") }
        } finally {
            provider.close()
        }
    }

    @Test
    fun `a 422 answer to a children request reaches the caller with the status and the code token in the message`() =
        runTest {
            val failure = childrenOfAFileRefused()

            assertEquals(422, failure.httpStatus, "the status is on the exception, machine-readable")
            assertTrue(failure.message.orEmpty().contains("\"code\":\"notSupported\""), "the Graph code rides in the message: ${failure.message}")
        }

    // #1453: `isNotAFolder` is the fix. It is looked up by name so that, with the fix absent, this test fails instead of
    // not compiling.
    @Test
    fun `the engine reads the 422 children answer as the not-a-folder refusal`() =
        runTest {
            val classifier = RemoteErrors::class.java.methods.firstOrNull { it.name == "isNotAFolder" }
            assertNotNull(classifier, "RemoteErrors.isNotAFolder is missing")

            assertTrue(classifier.invoke(RemoteErrors, childrenOfAFileRefused()) as Boolean, "the refusal to list a file's children is the not-a-folder signal")
        }
}
