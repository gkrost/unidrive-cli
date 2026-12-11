package org.krost.unidrive.engine

import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.PermanentDownloadFailureException
import org.krost.unidrive.ProviderException
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The one rule for "the provider says the item does not exist" (archive#1256 A): every shape a provider uses for absence
 * is recognised, and nothing that merely resembles it is.
 */
class RemoteErrorsTest {
    /** An exception outside the ProviderException hierarchy that names its status as `statusCode`, like a provider's own API exception. */
    private class StatusCodeException(
        val statusCode: Int,
    ) : RuntimeException("HTTP $statusCode")

    @Test
    fun `the typed not-found messages are absence`() {
        assertTrue(RemoteErrors.isNotFound(ProviderException("Item not found: /a")))
        assertTrue(RemoteErrors.isNotFound(ProviderException("Folder not found: x in /x/a")))
    }

    @Test
    fun `a typed RemoteItemNotFoundException is absence whatever its message says`() {
        assertTrue(RemoteErrors.isNotFound(org.krost.unidrive.RemoteItemNotFoundException("the thing vanished")))
        assertTrue(RemoteErrors.isAlreadyGone(org.krost.unidrive.RemoteItemNotFoundException("reworded")))
    }

    @Test
    fun `a provider exception that merely contains not found is not absence`() {
        assertFalse(RemoteErrors.isNotFound(ProviderException("upstream said: item not found, try later")))
        assertFalse(RemoteErrors.isNotFound(ProviderException("Bucket entry not found", httpStatus = 500)))
    }

    @Test
    fun `an HTTP 404 on a provider exception is absence, whatever the provider calls the field`() {
        // S3Exception, GraphApiException, InternxtApiException and DropboxApiException all pass their status as httpStatus.
        assertTrue(RemoteErrors.isNotFound(ProviderException("S3 has nothing at /k", httpStatus = 404)))
    }

    @Test
    fun `a status code outside the provider hierarchy and a wrapped one are absence`() {
        assertTrue(RemoteErrors.isNotFound(StatusCodeException(404)))
        assertTrue(RemoteErrors.isNotFound(RuntimeException("wrapped", StatusCodeException(404))))
        assertTrue(RemoteErrors.isNotFound(IOException("wrapped", ProviderException("gone", httpStatus = 404))))
    }

    @Test
    fun `a FileNotFoundException is absence`() {
        assertTrue(RemoteErrors.isNotFound(FileNotFoundException("localfs: no such item: /a")))
        assertTrue(RemoteErrors.isNotFound(RuntimeException("wrapped", FileNotFoundException("no such item"))))
    }

    @Test
    fun `anything that is not a proven absence is not absence`() {
        assertFalse(RemoteErrors.isNotFound(ProviderException("API error: 500", httpStatus = 500)))
        assertFalse(RemoteErrors.isNotFound(ProviderException("429 too many requests", httpStatus = 429)))
        assertFalse(RemoteErrors.isNotFound(ProviderException("Dropbox refused", httpStatus = 409)))
        assertFalse(RemoteErrors.isNotFound(StatusCodeException(503)))
        assertFalse(RemoteErrors.isNotFound(AuthenticationException("Token expired")))
        assertFalse(RemoteErrors.isNotFound(IOException("connection reset")))
        assertFalse(RemoteErrors.isNotFound(ProviderException("502 Bad Gateway: upstream /live.txt not found (404)")))
        assertFalse(RemoteErrors.isNotFound(RuntimeException("no cause")))
    }

    @Test
    fun `hasHttpStatus404 reads only the status, not the typed messages or a missing file`() {
        assertTrue(RemoteErrors.hasHttpStatus404(ProviderException("gone", httpStatus = 404)))
        assertTrue(RemoteErrors.hasHttpStatus404(RuntimeException("wrapped", StatusCodeException(404))))
        assertFalse(RemoteErrors.hasHttpStatus404(ProviderException("Item not found: /a")))
        assertFalse(RemoteErrors.hasHttpStatus404(FileNotFoundException("no such item")))
        assertFalse(RemoteErrors.hasHttpStatus404(PermanentDownloadFailureException("gone")))
    }

    // Graph's answer to the children URL of a file, as the OneDrive service folds it into the message (#1453): the code
    // is kept nowhere else.
    private val graphNotAFolder =
        """API error: 422 Unprocessable Entity - {"error":{"code":"notSupported",""" +
            """"message":"Children cannot be listed from an item that is not a folder. To get details on an item use the GET method on the item itself","innerError":{}}}"""

    // #1453: `isNotAFolder` is the fix under test. It is looked up by name so that, with the fix absent, the tests that
    // ask it fail instead of not compiling.
    private fun notAFolder(): (Throwable) -> Boolean {
        val classifier = RemoteErrors::class.java.methods.firstOrNull { it.name == "isNotAFolder" }
        assertNotNull(classifier, "RemoteErrors.isNotAFolder is missing")
        return { e -> classifier.invoke(RemoteErrors, e) as Boolean }
    }

    @Test
    fun `a 422 whose message carries the notSupported code is the not-a-folder refusal`() {
        val isNotAFolder = notAFolder()
        assertTrue(isNotAFolder(ProviderException(graphNotAFolder, httpStatus = 422)))
    }

    @Test
    fun `the not-a-folder refusal is read off the code token, never off the sentence`() {
        val isNotAFolder = notAFolder()
        // Graph's own sentence on a 422, with no code token.
        val sentence = "API error: 422 Unprocessable Entity - Children cannot be listed from an item that is not a folder."
        assertFalse(isNotAFolder(ProviderException(sentence, httpStatus = 422)))
        // The word inside a sentence beside another code is not the code.
        val mentioned =
            """API error: 422 - {"error":{"code":"invalidRequest","message":"This upload is notSupported on this drive"}}"""
        assertFalse(isNotAFolder(ProviderException(mentioned, httpStatus = 422)))
    }

    @Test
    fun `the notSupported code is the not-a-folder refusal only on a 422`() {
        val isNotAFolder = notAFolder()
        assertFalse(isNotAFolder(ProviderException(graphNotAFolder, httpStatus = 502)))
        assertFalse(isNotAFolder(ProviderException(graphNotAFolder)))
        assertFalse(isNotAFolder(IOException("connection reset")))
    }

    @Test
    fun `a 422 of another code is not the not-a-folder refusal`() {
        val isNotAFolder = notAFolder()
        val otherCode = graphNotAFolder.replace("\"notSupported\"", "\"invalidRequest\"")
        assertFalse(isNotAFolder(ProviderException(otherCode, httpStatus = 422)))
    }

    // The item exists: nothing that asks isNotFound (the engine, the mount, the download classification) may read the
    // refusal as a gone item. If this is loosened, a live file is treated as deleted.
    @Test
    fun `the not-a-folder refusal is not absence`() {
        assertFalse(RemoteErrors.isNotFound(ProviderException(graphNotAFolder, httpStatus = 422)))
    }
}
