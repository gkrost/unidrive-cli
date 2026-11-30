package org.krost.unidrive.internxt

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import org.krost.unidrive.ProviderException
import org.krost.unidrive.http.HttpRetryBudget
import javax.crypto.Cipher

internal suspend fun readEncryptedPrefix(client: HttpClient, budget: HttpRetryBudget, url: String, cipher: Cipher, length: Int): ByteArray {
    require(length in 1..4096)
    if (!runCatching { java.net.URI(url).scheme.equals("https", ignoreCase = true) }.getOrDefault(false)) {
        throw ProviderException("Internxt shard URL is not https")
    }
    budget.awaitSlot()
    val plaintext = client.prepareGet(url) {
        header(HttpHeaders.Range, "bytes=0-${length - 1}")
    }.execute { response ->
        if (response.status.value != 206) {
            throw ProviderException("Internxt shard did not honor a bounded content read: ${response.status}")
        }
        val bytes = ByteArray(length)
        val channel = response.bodyAsChannel()
        var read = 0
        while (read < length) {
            val n = channel.readAvailable(bytes, read, length - read)
            if (n < 0) break
            read += n
        }
        cipher.update(bytes, 0, read)
    }
    budget.recordSuccess()
    return plaintext
}
