package org.krost.unidrive.internxt

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.InsufficientRemoteSpaceException
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Live finding (2026-11-18, Internxt test account): the bridge answers an upload start with HTTP 420
 * `{"message":"Max space used"}` while the drive's usage still shows free space. That is a refusal for space, typed as
 * [InsufficientRemoteSpaceException]: not retried within the attempt, not a permanent refusal of the bytes (freeing space
 * lets the same upload go), and nothing is sent after the refused start.
 */
class InternxtRemoteSpaceRefusalTest {
    private val maxSpaceUsed = HttpStatusCode(420, "Enhance Your Calm") to """{"message":"Max space used"}"""

    private fun withDrive(
        cutoffMb: Int? = null,
        block: suspend (UploadDrive, InternxtProvider, Path) -> Unit,
    ) = runTest {
        val tmp = TestScratch.directory("ud-remote-space-")
        try {
            val drive = UploadDrive()
            val provider = rootedInternxtProvider(tmp, drive.engine) { c -> cutoffMb?.let { c.copy(uploadCutoffMb = it) } ?: c }
            try {
                block(drive, provider, tmp)
            } finally {
                provider.close()
            }
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    private fun local(tmp: Path): Path = tmp.resolve("f.txt").also { Files.writeString(it, "hello world") }

    @Test
    fun `a single-part start refused 420 Max space used fails typed as remote space, once`() =
        withDrive { drive, provider, tmp ->
            drive.startRefusal = maxSpaceUsed

            assertFailsWith<InsufficientRemoteSpaceException> { provider.upload(local(tmp), "/f.txt", existingRemoteId = null, onProgress = null) }

            assertEquals(1, drive.startCalls.get(), "the refused start is not repeated within the attempt")
            assertTrue(drive.createBodies.isEmpty() && drive.shardPutLengths.isEmpty(), "nothing is sent after the refusal")
        }

    @Test
    fun `a multipart start refused 420 Max space used fails typed as remote space`() =
        withDrive(cutoffMb = 0) { drive, provider, tmp ->
            drive.startRefusal = maxSpaceUsed

            assertFailsWith<InsufficientRemoteSpaceException> { provider.upload(local(tmp), "/f.txt", existingRemoteId = null, onProgress = null) }

            assertEquals(1, drive.startCalls.get())
        }

    @Test
    fun `a 420 with another message keeps its own type`() =
        withDrive { drive, provider, tmp ->
            drive.startRefusal = HttpStatusCode(420, "Enhance Your Calm") to """{"message":"slow down"}"""

            val failure = assertFailsWith<InternxtApiException> { provider.upload(local(tmp), "/f.txt", existingRemoteId = null, onProgress = null) }

            assertEquals(420, failure.statusCode)
        }

    // #1375: the refusal the engine defers on carries the drive's own figures (path-free), so a WARN line can show
    // which side is wrong when the bridge refuses while the drive still reports room.
    @Test
    fun `a_max_space_refusal_names_the_drive_s_usage_and_the_file_size`() =
        withDrive { drive, provider, tmp ->
            drive.startRefusal = maxSpaceUsed
            // The issue's account: 1 GiB plan, 894 MiB used - the drive reports room the bridge refuses to use.
            drive.quota = 938_000_000L to 1_073_741_824L

            val failure = assertFailsWith<InsufficientRemoteSpaceException> { provider.upload(local(tmp), "/f.txt", existingRemoteId = null, onProgress = null) }

            val detail = failure.detail ?: error("the refusal carries no figures: ${failure.message}")
            assertTrue(detail.contains("420: Max space used"), detail)
            assertTrue(detail.contains("135741824 bytes free"), "the drive's remaining figure: $detail")
            assertTrue(detail.contains("needs 11 bytes"), "the upload's size: $detail")
            assertFalse(detail.contains("f.txt"), detail)
            assertFalse(detail.contains(tmp.toString()), detail)
            assertEquals(
                "Internxt refused the upload of /f.txt: the account's storage is full (420: Max space used)",
                failure.message,
                "the message shown to the user keeps the path",
            )
        }

    @Test
    fun `a_quota_read_that_fails_leaves_the_refusal_as_it_was`() =
        withDrive { drive, provider, tmp ->
            drive.startRefusal = maxSpaceUsed
            // No quota configured: the fake refuses the usage read itself.

            val failure = assertFailsWith<InsufficientRemoteSpaceException> { provider.upload(local(tmp), "/f.txt", existingRemoteId = null, onProgress = null) }

            assertEquals(
                "Internxt refused the upload of /f.txt: the account's storage is full (420: Max space used)",
                failure.message,
                "the refusal keeps its message",
            )
            assertNull(failure.detail, "a failed usage read adds no figures")
            assertTrue(drive.requests.any { it.endsWith("/users/usage") }, "the drive's usage was read on the refusal: ${drive.requests}")
            assertEquals(1, drive.startCalls.get(), "the refused start is not repeated")
        }

    // #1418 review F1: the sentence is printed only when it is the expected fixed one. A bridge variant whose message
    // carries a name must not put the name (or that sentence) into `detail` - the text the deferral WARN prints
    // verbatim; the status digits stand alone. The user-facing message keeps the provider's answer, as on main.
    @Test
    fun `a_max_space_refusal_s_detail_carries_the_fixed_sentence_only`() =
        withDrive { drive, provider, tmp ->
            drive.startRefusal = HttpStatusCode(420, "Enhance Your Calm") to """{"message":"Max space used: hostage.bin"}"""
            drive.quota = 938_000_000L to 1_073_741_824L

            val failure = assertFailsWith<InsufficientRemoteSpaceException> { provider.upload(local(tmp), "/f.txt", existingRemoteId = null, onProgress = null) }

            val detail = failure.detail ?: error("the refusal carries no figures: ${failure.message}")
            assertFalse(detail.contains("hostage.bin"), detail)
            assertFalse(detail.contains("Max space used: hostage.bin"), detail)
            assertTrue(detail.startsWith("(420) the drive reports 135741824 bytes free"), detail)
            assertTrue(detail.contains("needs 11 bytes"), detail)
            assertEquals(
                "Internxt refused the upload of /f.txt: the account's storage is full (420: Max space used: hostage.bin)",
                failure.message,
                "the message shown to the user keeps the provider's answer",
            )
        }
}
