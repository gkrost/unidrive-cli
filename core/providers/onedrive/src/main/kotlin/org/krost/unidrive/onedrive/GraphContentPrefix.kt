package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import org.krost.unidrive.ProviderException
import org.krost.unidrive.http.assertNotHtml

internal suspend fun readGraphPrefix(client: HttpClient, url: String, bearer: String?, length: Int, itemId: String): ByteArray =
    client.prepareGet(url) {
        if (bearer != null) bearerAuth(bearer)
        header(HttpHeaders.Range, "bytes=0-${length - 1}")
    }.execute { response ->
        if (response.status != HttpStatusCode.PartialContent) {
            throw ProviderException("OneDrive did not honor a bounded content read for $itemId: ${response.status}")
        }
        assertNotHtml(response, contextMsg = "Read prefix itemId=$itemId")
        val bytes = ByteArray(length)
        val channel = response.bodyAsChannel()
        var read = 0
        while (read < length) {
            val n = channel.readAvailable(bytes, read, length - read)
            if (n < 0) break
            read += n
        }
        bytes.copyOf(read)
    }

internal suspend fun GraphApiService.readPrefix(itemId: String, length: Int): ByteArray {
    require(length in 1..4096)
    val item = fetchItem(itemId)
    refuseIfMalware(item, itemId)
    refuseIfPackage(item, itemId)
    val url = item.downloadUrl ?: "${itemUrl(itemId)}/content"
    val bearer = if (item.downloadUrl == null) tokenProvider(false, null) else null
    return readGraphPrefix(httpClient, url, bearer, length, itemId)
}
