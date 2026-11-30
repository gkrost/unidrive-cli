package org.krost.unidrive.s3

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.ProviderException
import org.krost.unidrive.testing.TestScratch
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class S3PrefixReadTest {
    private val totalChunks = 1024
    private val chunk = ByteArray(64 * 1024)

    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun `an ignored Range is refused before the full body is consumed`() = runTest {
        val produced = AtomicLong()
        val engine = MockEngine {
            val body = GlobalScope.writer(Dispatchers.IO) {
                repeat(totalChunks) {
                    channel.writeFully(chunk)
                    produced.addAndGet(chunk.size.toLong())
                }
            }
            respond(body.channel, HttpStatusCode.OK, headersOf("Content-Length", (totalChunks.toLong() * chunk.size).toString()))
        }
        val provider = S3Provider(S3Config("b", "us-east-1", "http://localhost:9000", "AK", "SK", TestScratch.directory("s3-prefix-home")), engine)

        assertFailsWith<ProviderException> { provider.readContentPrefix("f.bin", "/f.bin", 6) }

        assertTrue(produced.get() < 4L * 1024 * 1024, "the 64 MiB body must not be read for a refused prefix, read ${produced.get()} bytes")
    }
}
