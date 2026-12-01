package org.krost.unidrive.hydration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.ProviderException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * gkrost/unidrive-cli#1211: the mount's folder create retries a transient provider failure instead of failing a user's
 * FUSE mkdir on one 5xx (Graph and Dropbox retry only 503 themselves). One test per invariant; through the real
 * [HydrationImpl] over [HydrationTestEnv]. The provider scripts its attempts through the fake's `onCreateFolder` hook,
 * the seam's own shape (a [ProviderException] with an [ProviderException.httpStatus]).
 */
class HydrationMkdirTransientRetryTest {
    /** A [ProviderException] of [status], the shape a provider's 5xx reaches this seam with. */
    private fun refused(status: Int) = ProviderException("Create folder failed: $status Service Unavailable", httpStatus = status)

    /** The provider's createFolder throws [failure] once, then succeeds; signals the failed attempt through [landed]. */
    private fun failOnceThenSucceed(
        env: HydrationTestEnv,
        failure: Exception,
        landed: CompletableDeferred<Unit>? = null,
    ) {
        val attempts = AtomicInteger(0)
        env.providerForTest.onCreateFolder = { _ ->
            if (attempts.incrementAndGet() == 1) {
                landed?.complete(Unit)
                throw failure
            }
        }
    }

    @Test
    fun `mkdir_succeeds_after_one_transient_5xx`() =
        runTest {
            val env = HydrationTestEnv(recoveryUploadScope = this)
            failOnceThenSucceed(env, refused(502))

            val result = env.hydration.mkdir("/p")

            assertEquals(MkdirResult.Ok, result, "the second attempt made the folder")
            assertEquals(2, env.providerForTest.createdFolders.size, "one ask, one retry")
        }

    @Test
    fun `mkdir_does_not_retry_client_errors`() =
        runTest {
            val env = HydrationTestEnv(recoveryUploadScope = this)
            env.providerForTest.onCreateFolder = { _ -> throw refused(400) }

            val result = env.hydration.mkdir("/p")

            assertIs<MkdirResult.Failed>(result)
            assertEquals(1, env.providerForTest.createdFolders.size, "a 4xx fails on the first ask")
        }

    @Test
    fun `co_waiting_mkdir_sees_the_final_result`() =
        runTest {
            val env = HydrationTestEnv(recoveryUploadScope = this)
            val firstAttemptLanded = CompletableDeferred<Unit>()
            failOnceThenSucceed(env, refused(502), firstAttemptLanded)

            val first = async { env.hydration.mkdirParents("/p") }
            // The first caller has asked the provider (and holds the flight for "/p") before the second starts: the
            // second joins the run mid-retry and must be told the final answer, not the attempt that failed.
            firstAttemptLanded.await()
            val second = async { env.hydration.mkdirParents("/p") }

            assertEquals(MkdirResult.Ok, first.await())
            assertEquals(MkdirResult.Ok, second.await(), "the co-waiter shares the retried run's final answer")
            assertEquals(2, env.providerForTest.createdFolders.size, "both callers share one retried ask")
        }

    @Test
    fun `mkdir_fails_after_three_transient_failures`() =
        runTest {
            val env = HydrationTestEnv(recoveryUploadScope = this)
            env.providerForTest.onCreateFolder = { _ -> throw refused(502) }

            val result = env.hydration.mkdir("/p")

            assertIs<MkdirResult.Failed>(result)
            assertEquals(3, env.providerForTest.createdFolders.size, "the bound of the mount's ladder")
        }

    @Test
    fun `mkdir_succeeds_after_one_connection_phase_transport_failure`() =
        runTest {
            val env = HydrationTestEnv(recoveryUploadScope = this)
            failOnceThenSucceed(env, java.net.SocketException("Connection reset"))

            val result = env.hydration.mkdir("/p")

            assertEquals(MkdirResult.Ok, result, "the second attempt made the folder")
            assertEquals(2, env.providerForTest.createdFolders.size, "one ask, one retry")
        }

    @Test
    fun `mkdir_does_not_retry_a_dns_failure`() =
        runTest {
            val env = HydrationTestEnv(recoveryUploadScope = this)
            env.providerForTest.onCreateFolder = { _ -> throw java.net.UnknownHostException("provider.example") }

            val result = env.hydration.mkdir("/p")

            assertIs<MkdirResult.Failed>(result)
            assertEquals(1, env.providerForTest.createdFolders.size, "the retry taxonomy names DNS a misconfiguration, not a blip")
        }
}
