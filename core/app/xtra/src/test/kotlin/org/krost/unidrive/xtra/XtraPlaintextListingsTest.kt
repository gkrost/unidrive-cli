package org.krost.unidrive.xtra

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.CloudItem
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.ProviderException
import org.krost.unidrive.sync.FakeCloudProvider
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class XtraPlaintextListingsTest {
    private val pass = "testpass1234".toCharArray()
    private val plaintext = "sized from its own header"

    private fun item(
        path: String,
        size: Long,
    ) = CloudItem("id-$path", path.substringAfterLast('/'), path, size, false, null, null, null, null, version = "v1")

    private fun strategies(dir: Path): List<XtraEncryptionStrategy> {
        val rsa = XtraKeyManager(dir.resolve("xtra.key")).also { it.generate(pass) }
        val age = XtraAgeKeyStore(dir.resolve("xtra-age.key")).also { it.generate(pass) }
        val tink = XtraTinkKeyStore(dir.resolve("xtra-tink.key")).also { it.generate(pass) }
        val sym = XtraSymmetricKeyStore(dir.resolve("xtra-sym.key")).also { it.generate(pass) }
        return listOf(
            AesGcmStrategy(lazy { rsa }),
            AgeV1Strategy(lazy { age }, { pass }),
            TinkStreamingStrategy(lazy { tink }, { pass }),
            AesGcmStrategy.symmetric(lazy { sym }),
        )
    }

    private fun upload(
        inner: CloudProvider,
        strategy: XtraEncryptionStrategy,
        source: Path,
        path: String,
    ) = runBlocking { XtraEncryptedProvider(XtraPlaintextListings(inner, strategy), strategy).upload(source, path) }

    @Test
    fun `a stored file of every algorithm is sized from its own header under any active algorithm`() {
        val dir = TestScratch.directory("xtra-sizing-table")
        val inner = FakeCloudProvider()
        val source = dir.resolve("source.txt").also { Files.writeString(it, plaintext) }
        val all = strategies(dir)
        all.forEach { upload(inner, it, source, "/alg-${it.algorithmId}.txt") }
        assertEquals(setOf<Byte>(1, 2, 3, 4), all.map { it.algorithmId }.toSet())
        inner.childrenByParent["/"] = all.map { item("/alg-${it.algorithmId}.txt", inner.files.getValue("/alg-${it.algorithmId}.txt").size.toLong()) }

        for (active in all) {
            val sizes = runBlocking { XtraPlaintextListings(inner, active).listChildren("/") }.associate { it.path to it.size }
            all.forEach {
                assertEquals(plaintext.length.toLong(), sizes["/alg-${it.algorithmId}.txt"], "algorithm ${it.algorithmId} stored, ${active.algorithmId} active")
            }
        }
    }

    private class MovingProvider(
        private val sizingFailure: Throwable,
    ) : CloudProvider by FakeCloudProvider() {
        val moves = AtomicInteger()

        override suspend fun move(
            fromPath: String,
            toPath: String,
        ): CloudItem = moved(toPath)

        override suspend fun moveById(
            remoteId: String,
            fromPath: String,
            toPath: String,
        ): CloudItem = moved(toPath)

        private fun moved(toPath: String): CloudItem {
            moves.incrementAndGet()
            return CloudItem("id", toPath.substringAfterLast('/'), toPath, 99L, false, null, null, null, null, version = "v1")
        }

        override suspend fun readContentPrefix(
            remoteId: String,
            remotePath: String,
            length: Int,
        ): ByteArray = throw sizingFailure
    }

    private fun listingsOver(inner: CloudProvider) = XtraPlaintextListings(inner, AesGcmStrategy(lazy { error("no key") }))

    @Test
    fun `a move stays successful and is made once when the prefix read of its result fails`() {
        val inner = MovingProvider(ProviderException("transient prefix failure"))
        val listings = listingsOver(inner)

        val moved = runBlocking { listings.move("/a.txt", "/b.txt") }

        assertEquals("/b.txt", moved.path)
        assertEquals(1, inner.moves.get())
    }

    @Test
    fun `a moveById stays successful and is made once when the prefix read of its result fails`() {
        val inner = MovingProvider(ProviderException("transient prefix failure"))
        val listings = listingsOver(inner)

        val moved = runBlocking { listings.moveById("id", "/a.txt", "/b.txt") }

        assertEquals("/b.txt", moved.path)
        assertEquals(1, inner.moves.get())
    }

    @Test
    fun `a cancelled prefix read after a move still cancels the caller`() {
        val listings = listingsOver(MovingProvider(CancellationException("cancelled")))

        val thrown = runBlocking { runCatching { listings.move("/a.txt", "/b.txt") }.exceptionOrNull() }

        assertIs<CancellationException>(thrown)
    }

    @Test
    fun `an empty file is listed without a prefix request beside its encrypted sibling`() {
        val dir = TestScratch.directory("xtra-empty-sibling")
        val fake = FakeCloudProvider()
        val strategy = strategies(dir).first()
        val source = dir.resolve("source.txt").also { Files.writeString(it, plaintext) }
        upload(fake, strategy, source, "/enc.txt")
        fake.files["/empty.txt"] = ByteArray(0)
        fake.childrenByParent["/"] = listOf(item("/empty.txt", 0L), item("/enc.txt", fake.files.getValue("/enc.txt").size.toLong()))
        // S3 answers a ranged read of an empty object with a 416, which the provider raises.
        val inner = object : CloudProvider by fake {
            override suspend fun readContentPrefix(
                remoteId: String,
                remotePath: String,
                length: Int,
            ): ByteArray = if (remotePath == "/empty.txt") throw ProviderException("S3 GET failed (416 InvalidRange)") else fake.readContentPrefix(remoteId, remotePath, length)
        }

        val sizes = runBlocking { XtraPlaintextListings(inner, strategy).listChildren("/") }.associate { it.path to it.size }

        assertEquals(mapOf("/empty.txt" to 0L, "/enc.txt" to plaintext.length.toLong()), sizes)
    }
}
