package org.krost.unidrive.dropbox

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.RemoteItemNotFoundException
import org.krost.unidrive.RemoteNotAFolderException
import org.krost.unidrive.dropbox.FakeDropbox.Answer
import org.krost.unidrive.testing.TestScratch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * #1453: `files/list_folder` answers a file with HTTP 409 `path/not_folder` and a missing path with `path/not_found`.
 * Both were passed through as they came, so `ls --live <file>` on Dropbox failed with the raw 409 and `ls --live
 * <missing>` bypassed `no such remote path`. The listing turns them into the typed signals the engine's
 * `RemoteErrors.isNotAFolder` and `RemoteErrors.isNotFound` read, as the metadata lookup does for not-found.
 */
class DropboxListChildrenSignalTest {
    private val dir = TestScratch.directory("dropbox-list-signal")
    private val fake = FakeDropbox()
    private val provider = FakeDropbox.provider(fake, dir)

    private fun refusal(tag: String) = Answer(409, """{"error_summary":"path/$tag/..","error":{".tag":"path","path":{".tag":"$tag"}}}""")

    @Test
    fun `listing a file is the typed not-a-folder refusal`() =
        runTest {
            fake.on("files/list_folder") { refusal("not_folder") }

            val failure = assertFailsWith<RemoteNotAFolderException> { provider.listChildren("/a.txt") }

            assertEquals(409, failure.httpStatus, "the provider's own status rides on the exception")
            assertIs<DropboxApiException>(failure.cause, "the Dropbox answer stays the cause")
        }

    @Test
    fun `listing a missing path is the typed not-found signal`() =
        runTest {
            fake.on("files/list_folder") { refusal("not_found") }

            val failure = assertFailsWith<RemoteItemNotFoundException> { provider.listChildren("/missing") }

            assertTrue(failure.message.orEmpty().startsWith("Item not found: "), failure.message)
            assertEquals(404, failure.httpStatus)
            assertIs<DropboxApiException>(failure.cause, "the Dropbox answer stays the cause")
        }

    @Test
    fun `another listing refusal is passed through as it came`() =
        runTest {
            fake.on("files/list_folder") { refusal("malformed_path") }

            assertEquals(409, assertFailsWith<DropboxApiException> { provider.listChildren("/x") }.status)
        }
}
