package org.krost.unidrive.s3

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.FrozenNames
import org.krost.unidrive.HttpDefaults
import org.krost.unidrive.ProviderException
import org.krost.unidrive.RemoteConflictException
import org.krost.unidrive.http.EndpointClassifier
import org.krost.unidrive.http.HttpRetryBudget
import org.krost.unidrive.http.RequestId
import org.krost.unidrive.http.RequestInFlight
import org.krost.unidrive.http.RetryOutcome
import org.krost.unidrive.http.RequestMetricsSink
import org.krost.unidrive.http.RequestMetricsTap
import org.krost.unidrive.http.UploadProgress
import org.krost.unidrive.http.UploadTimeoutPolicy
import org.krost.unidrive.http.UploadWatchdogException
import org.krost.unidrive.http.UploadWatchdogLimits
import org.krost.unidrive.http.parseRetryAfterHeader
import org.krost.unidrive.http.unidriveHttpClient
import org.krost.unidrive.http.readBoundedErrorBody
import org.krost.unidrive.http.retrying
import org.krost.unidrive.http.truncateErrorBody
import org.krost.unidrive.http.progressTrackingSourceBody
import org.krost.unidrive.http.progressTrackingSourceRangeBody
import org.krost.unidrive.http.throttleWaitMs
import org.krost.unidrive.http.withUploadWatchdog
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.http.StagedDownloadResult
import org.krost.unidrive.http.writeStagedDownload
import org.krost.unidrive.http.writeStagedDownloadHashing
import org.krost.unidrive.s3.SigV4Signer.Companion.uriEncode
import org.w3c.dom.Element
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.HexFormat
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** An S3 refusal: the HTTP [status] and S3's error [code] (`NoSuchKey`, `NoSuchUpload`, `PreconditionFailed`, ...). */
class S3Exception(
    message: String,
    val status: Int,
    val code: String,
    requestId: String? = null,
) : ProviderException(message, requestId = requestId, httpStatus = status)

/** The credential-less doctor probe's answer: the [status], and the bucket region a redirect names when it does. */
class AnonymousProbeAnswer(
    val status: Int,
    val bucketRegion: String? = null,
)

/** A key `DeleteObjects` did not delete, as the call's `<Error>` reports it. */
data class S3DeleteRefusal(
    val key: String,
    val code: String,
    val message: String,
    val requestId: String?,
)

/** One object as a listing or a HEAD reports it. [etag] is without quotes; [mtime] is `x-amz-meta-mtime` when a HEAD read it. */
data class S3Object(
    val key: String,
    val etag: String?,
    val size: Long,
    val lastModified: Instant?,
    val mtime: Instant? = null,
    // Set by a HEAD: the object is stored with SSE-KMS (x-amz-server-side-encryption: aws:kms, DSSE included) or with
    // SSE-C, either of which replaces the ETag-is-the-MD5 rule. A listing cannot establish the encryption kind.
    val sseKmsOrCustomer: Boolean = false,
    val encryptionKnown: Boolean = false,
    val proofSha256: String? = null,
)

/**
 * What a PUT's answer says about the object it stored (gkrost/unidrive-cli#574): the ETag, the server's `Date` in whole seconds
 * (the time of the answer, not the object's `Last-Modified`), and the encryption kind when the answer names one.
 */
data class S3PutResult(
    val etag: String?,
    val serverDate: Instant?,
    val sseKmsOrCustomer: Boolean,
    val encryptionKnown: Boolean,
)

data class S3ListPage(
    val objects: List<S3Object>,
    val prefixes: List<String>,
    val nextToken: String?,
)

data class S3Part(
    val number: Int,
    val etag: String,
    val size: Long,
)

/**
 * The S3 REST API, path-style, signed with [SigV4Signer]. Payloads are sent unsigned (`UNSIGNED-PAYLOAD`, over TLS)
 * except the small XML bodies, whose SHA-256 is signed. Every request takes a slot from the shared [budget]; a 500,
 * 503 (SlowDown) or 429 is retried with backoff, since every S3 call used here is safe to repeat. Anything else
 * reaches the caller.
 */
class S3Api(
    private val config: S3Config,
    engine: HttpClientEngine? = null,
    private val clock: () -> Instant = Instant::now,
    private val budget: HttpRetryBudget = HttpRetryBudget(maxConcurrency = MAX_CONCURRENCY),
    private val uploadWatchdog: UploadWatchdogLimits = UploadWatchdogLimits.DEFAULT,
    // How long the body of a GET may take once its headers are in, from the Content-Length they declare. A test passes a short one.
    private val downloadBodyTimeoutMs: (declaredBytes: Long?) -> Long = ::defaultDownloadBodyTimeoutMs,
    // The read-idle limit of every call: the only watchdog of a GET while its headers are awaited. A test passes a short one.
    socketTimeoutMs: Long = HttpDefaults.SOCKET_TIMEOUT_MS,
    // The attempts open now, for daemon.status's `requests` object (gkrost/unidrive-cli#1214); the client counts into
    // it. A parameter so that a test can read the registry it drives.
    private val requestInFlight: RequestInFlight = RequestInFlight(),
) : AutoCloseable {

    private val log = org.slf4j.LoggerFactory.getLogger(S3Api::class.java)
    // How far S3's clock is ahead of this host's (negative: behind), learned from a RequestTimeTooSkewed answer. A
    // signature carries its time and S3 refuses one more than 15 minutes off; a VM resumed with a stale clock signed
    // every request wrong and read as refused keys (#453 item 4). Every later signature carries the corrected time.
    @Volatile
    private var clockOffsetMs: Long = 0L
    private val signer = SigV4Signer(config.accessKey, config.secretKey, config.region) { clock().plusMillis(clockOffsetMs) }
    private val metrics = RequestMetricsTap()
    private val httpClient: HttpClient = s3HttpClient(metrics, config, engine, socketTimeoutMs, inFlight = requestInFlight)
    private val base = config.endpoint.trimEnd('/')

    fun attachRequestMetrics(sink: RequestMetricsSink?) {
        metrics.sink = sink
    }

    /**
     * The api's own account of its requests, for daemon.status's `requests` object (gkrost/unidrive-cli#1214): calls in
     * flight per endpoint class with the oldest's age, and the free and reserved slots of the throttle budget (s3).
     * Reads state only. The budget paces its calls without a permit (see [HttpRetryBudget.withPermit]), so the free
     * slots move only when a throttle storm has halved the bound.
     */
    fun requestStatus(): org.krost.unidrive.http.RequestStatusSnapshot =
        org.krost.unidrive.http.RequestStatusSnapshot(
            requestInFlight.snapshot(),
            mapOf("s3" to budget.freeSlots()),
            requestInFlight.totals(),
            mapOf("s3" to budget.reservedSlots),
        )

    override fun close() = httpClient.close()

    // ── listing and metadata ──

    suspend fun list(
        prefix: String,
        delimiter: String? = null,
        startAfter: String? = null,
        token: String? = null,
        maxKeys: Int = 1000,
    ): S3ListPage {
        val query =
            buildList {
                add("list-type" to "2")
                add("max-keys" to maxKeys.toString())
                // XML 1.0 cannot carry a key with a control character (ASCII 0-10); S3 answers Key and Prefix
                // URL-encoded when asked, so one such key does not fail the parse of the whole page.
                add("encoding-type" to "url")
                if (prefix.isNotEmpty()) add("prefix" to uriEncode(prefix))
                if (delimiter != null) add("delimiter" to uriEncode(delimiter))
                if (startAfter != null && token == null) add("start-after" to uriEncode(startAfter))
                if (token != null) add("continuation-token" to uriEncode(token))
            }
        val root = xml(requireOk(send(HttpMethod.Get, null, query)).bodyAsText())
        // Decode only what the answer says it encoded: a store that ignores encoding-type returns raw names.
        val decode: (String) -> String =
            if (root.text("EncodingType") == "url") {
                { java.net.URLDecoder.decode(it, Charsets.UTF_8) }
            } else {
                { it }
            }
        return S3ListPage(
            objects =
                root.children("Contents").map {
                    S3Object(
                        key = decode(it.text("Key") ?: ""),
                        etag = it.text("ETag")?.trim('"'),
                        size = it.text("Size")?.toLongOrNull() ?: 0,
                        lastModified = it.text("LastModified")?.let(::parseIso),
                    )
                },
            prefixes = root.children("CommonPrefixes").mapNotNull { it.text("Prefix")?.let(decode) },
            nextToken = root.text("NextContinuationToken")?.takeIf { root.text("IsTruncated") == "true" },
        )
    }

    /** The object at [key], or null when there is none. */
    suspend fun head(key: String): S3Object? = headKeeping(key)?.first

    /**
     * [head], with the headers a copy of the object onto itself must send again to keep it as it is (#968): its user metadata
     * (`x-amz-meta-*`, names lower-cased), its content headers, its storage class and its SSE-S3 encryption; a REPLACE copy
     * keeps none of them.
     */
    suspend fun headKeeping(key: String): Pair<S3Object, Map<String, String>>? {
        S3Keys.requireAddressable(key)
        val response = send(HttpMethod.Head, key)
        if (response.status.value == 404) return null
        requireOk(response)
        val kept =
            response.headers.entries().mapNotNull { (name, values) ->
                name.lowercase().takeIf { it.startsWith("x-amz-meta-") || it in SELF_COPY_HEADERS }?.let { it to values.first() }
            }.toMap()
        return S3Object(
            key = key,
            etag = response.headers["ETag"]?.trim('"'),
            size = response.headers["Content-Length"]?.toLongOrNull() ?: 0,
            lastModified = response.headers["Last-Modified"]?.let(::parseHttpDate),
            mtime = response.headers[MTIME_HEADER]?.let(::parseEpoch),
            sseKmsOrCustomer =
                response.headers["x-amz-server-side-encryption"]?.startsWith("aws:kms") == true ||
                response.headers["x-amz-server-side-encryption-customer-algorithm"] != null,
            encryptionKnown = true,
            proofSha256 = response.headers["x-amz-meta-" + FrozenNames.S3_SHA256_METADATA_KEY],
        ) to kept
    }

    // ── content ──

    /**
     * Downloads [key] to [destination] through a staging sibling moved over it only when complete: one GET, nothing before it.
     *
     * Ktor counts a request timeout up to the end of the `execute` block, and a size-based cap cannot be set before the
     * size is known, so the call itself is unbounded and the cap is applied to the body once the headers are in, sized from
     * the GET's own `Content-Length` (what a HEAD first used to supply). Until the headers arrive the connect and the
     * read-idle socket timeout are the watchdog; during the body the read-idle timeout still is the stall detector and the
     * size-based cap only ends a transfer that is steady but too slow for the floor throughput. A missing `Content-Length`
     * gets the flat floor. The same header is what [writeStagedDownload] checks the byte count against.
     */
    suspend fun get(
        key: String,
        destination: Path,
    ): Long = fetch(key, destination, hashing = false).bytes

    /** [get] that also answers the SHA-256 of the bytes, computed as they are written (#1406), and the stats of the file it left. */
    suspend fun getHashing(
        key: String,
        destination: Path,
        remotePath: String,
    ): StagedDownloadResult =
        try {
            fetch(key, destination, hashing = true)
        } catch (e: S3Exception) {
            if (e.status == 404) throw org.krost.unidrive.PermanentDownloadFailureException("S3 has no object at '$remotePath' any more", e, e.requestId)
            throw e
        }

    private suspend fun fetch(
        key: String,
        destination: Path,
        hashing: Boolean,
    ): StagedDownloadResult {
        S3Keys.requireAddressable(key)
        return budget.retrying { corrected, retries ->
            val statement =
                httpClient.prepareRequest {
                    signed(HttpMethod.Get, key, emptyList(), emptyMap(), SigV4Signer.EMPTY_SHA256)
                    timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS }
                }
            statement.execute { response ->
                when {
                    isRetryable(response.status.value) && retries < MAX_ATTEMPTS ->
                        RetryOutcome.Retry(backoffMs(response, retries), throttle = isThrottle(response.status.value))
                    !response.status.isSuccess() -> {
                        val body = readBoundedErrorBody(response)
                        if (!corrected && learnedClockSkew(response, body)) RetryOutcome.RetryAuth else throw failure(response, body, "GET")
                    }
                    else -> {
                        budget.recordSuccess()
                        val declared = response.contentLength()
                        val limitMs = downloadBodyTimeoutMs(declared)
                        // Not redundant with the IO switch inside writeStagedDownload: withTimeoutOrNull takes its timer from the dispatcher it is
                        // entered on. Under runTest that is virtual time, the cap fires at once while the real body is still arriving. On IO it is the wall clock.
                        val written =
                            withContext(Dispatchers.IO) {
                                withTimeoutOrNull(limitMs) {
                                    val what = "S3 download of '$key'"
                                    if (hashing) {
                                        writeStagedDownloadHashing(response.bodyAsChannel(), destination, declared, what)
                                    } else {
                                        StagedDownloadResult(writeStagedDownload(response.bodyAsChannel(), destination, declared, what), null, 0L, 0L)
                                    }
                                }
                            } ?: throw HttpRequestTimeoutException(response.call.request.url.toString(), limitMs)
                        RetryOutcome.Done(written)
                    }
                }
            }
        }
    }

    /**
     * PUTs [file] (or an empty body) to [key] with [meta]; [ifMatch] makes it conditional, [ifNoneMatch] makes it a create
     * that a taken key refuses (`If-None-Match: *`). Returns what the answer carries about the new object.
     */
    suspend fun put(
        key: String,
        file: Path?,
        meta: Map<String, String> = emptyMap(),
        ifMatch: String? = null,
        ifNoneMatch: Boolean = false,
        contentMd5: ByteArray? = null,
    ): S3PutResult {
        S3Keys.requireAddressable(key)
        return putFrom(key, file?.let { org.krost.unidrive.PathUploadSource(it) }, meta, ifMatch, ifNoneMatch, contentMd5)
    }

    /** [put] of the bytes of [source] (GHSA-2gr6 item 2: X-tra's ciphertext is no file); null puts an empty body. */
    suspend fun putFrom(
        key: String,
        source: org.krost.unidrive.UploadSource?,
        meta: Map<String, String> = emptyMap(),
        ifMatch: String? = null,
        ifNoneMatch: Boolean = false,
        contentMd5: ByteArray? = null,
    ): S3PutResult {
        S3Keys.requireAddressable(key)
        val size = source?.length ?: 0L
        // [contentMd5] is the MD5 of the bytes of [file] as they were read before this call: S3 answers 400 BadDigest, and stores
        // nothing, when what it received is not those bytes (the file changed since, or the body was damaged on the way).
        val headers =
            meta.mapKeys { "x-amz-meta-${it.key}" } + conditionHeaders(ifMatch, ifNoneMatch) +
                listOfNotNull(contentMd5?.let { "Content-MD5" to Base64.getEncoder().encodeToString(it) })
        val response =
            if (source != null) {
                send(HttpMethod.Put, key, emptyList(), headers, SigV4Signer.UNSIGNED_PAYLOAD, watched = WatchedBody(size) { progressTrackingSourceBody(source, it) })
            } else {
                send(HttpMethod.Put, key, emptyList(), headers, SigV4Signer.UNSIGNED_PAYLOAD) { ByteArray(0) }
            }
        val answer = requireOk(response, "PUT").headers
        val kms = answer["x-amz-server-side-encryption"]
        val customer = answer["x-amz-server-side-encryption-customer-algorithm"]
        return S3PutResult(
            etag = answer["ETag"]?.trim('"'),
            serverDate = answer["Date"]?.let(::parseHttpDate),
            sseKmsOrCustomer = kms?.startsWith("aws:kms") == true || customer != null,
            // An answer that names no encryption does not prove there is none: only a named kind is known.
            encryptionKnown = kms != null || customer != null,
        )
    }

    // ── multipart ──

    suspend fun createMultipart(
        key: String,
        meta: Map<String, String>,
    ): String {
        S3Keys.requireAddressable(key)
        val response = send(HttpMethod.Post, key, listOf("uploads" to ""), meta.mapKeys { "x-amz-meta-${it.key}" })
        return xml(requireOk(response).bodyAsText()).text("UploadId") ?: throw ProviderException("S3 started a multipart upload without an id")
    }

    /** Uploads [length] bytes of [file] from [offset] as part [number], streamed; [md5] is their MD5 (S3 checks it). */
    suspend fun uploadPart(
        key: String,
        uploadId: String,
        number: Int,
        file: Path,
        offset: Long,
        length: Long,
        md5: ByteArray,
    ): String = uploadPartFrom(key, uploadId, number, org.krost.unidrive.PathUploadSource(file), offset, length, md5)

    /** [uploadPart] of [length] bytes of [source] from [offset] (GHSA-2gr6 item 2). */
    suspend fun uploadPartFrom(
        key: String,
        uploadId: String,
        number: Int,
        source: org.krost.unidrive.UploadSource,
        offset: Long,
        length: Long,
        md5: ByteArray,
    ): String {
        S3Keys.requireAddressable(key)
        val response =
            send(
                HttpMethod.Put,
                key,
                listOf("partNumber" to number.toString(), "uploadId" to uriEncode(uploadId)),
                mapOf("Content-MD5" to Base64.getEncoder().encodeToString(md5)),
                SigV4Signer.UNSIGNED_PAYLOAD,
                watched = WatchedBody(length) { progressTrackingSourceRangeBody(source, offset, length, it) },
            )
        return requireOk(response).headers["ETag"]?.trim('"') ?: throw ProviderException("S3 accepted part $number without an ETag")
    }

    /** Copies [range] of [sourceKey] into part [number]: how an object above [S3Config.MAX_SINGLE_COPY] is copied. */
    suspend fun uploadPartCopy(
        key: String,
        uploadId: String,
        number: Int,
        sourceKey: String,
        range: LongRange,
    ): String {
        S3Keys.requireAddressable(key)
        S3Keys.requireAddressable(sourceKey)
        val response =
            send(
                HttpMethod.Put,
                key,
                listOf("partNumber" to number.toString(), "uploadId" to uriEncode(uploadId)),
                mapOf("x-amz-copy-source" to copySource(sourceKey), "x-amz-copy-source-range" to "bytes=${range.first}-${range.last}"),
            )
        // A copy can fail after the 200 status line; the error is then the body.
        val root = xml(requireOk(response).bodyAsText())
        if (root.tagName == "Error") throw S3Exception("S3 part copy failed: ${root.text("Message")}", 200, root.text("Code") ?: "")
        return root.text("ETag")?.trim('"') ?: throw ProviderException("S3 copied part $number without an ETag")
    }

    suspend fun completeMultipart(
        key: String,
        uploadId: String,
        parts: List<Pair<Int, String>>,
        ifMatch: String? = null,
        ifNoneMatch: Boolean = false,
    ): String? {
        S3Keys.requireAddressable(key)
        val body =
            parts.sortedBy { it.first }.joinToString("", "<CompleteMultipartUpload>", "</CompleteMultipartUpload>") { (n, etag) ->
                "<Part><PartNumber>$n</PartNumber><ETag>\"$etag\"</ETag></Part>"
            }.toByteArray(Charsets.UTF_8)
        val response =
            send(
                HttpMethod.Post,
                key,
                listOf("uploadId" to uriEncode(uploadId)),
                conditionHeaders(ifMatch, ifNoneMatch),
                SigV4Signer.sha256Hex(body),
            ) { body }
        val root = xml(requireOk(response, "CompleteMultipartUpload").bodyAsText())
        if (root.tagName == "Error") {
            val code = root.text("Code") ?: ""
            if (code == "PreconditionFailed") throw RemoteConflictException("'$key' changed on S3 since it was last synced")
            throw S3Exception("S3 could not complete the upload of '$key': ${root.text("Message")}", 200, code)
        }
        return root.text("ETag")?.trim('"')
    }

    suspend fun abortMultipart(
        key: String,
        uploadId: String,
    ) {
        S3Keys.requireAddressable(key)
        val response = send(HttpMethod.Delete, key, listOf("uploadId" to uriEncode(uploadId)))
        if (response.status.value != 404) requireOk(response)
    }

    /** The parts uploaded so far, or null when the upload no longer exists (completed, aborted or expired). */
    suspend fun listParts(
        key: String,
        uploadId: String,
    ): List<S3Part>? {
        S3Keys.requireAddressable(key)
        val parts = mutableListOf<S3Part>()
        var marker: String? = null
        do {
            val query = listOfNotNull("uploadId" to uriEncode(uploadId), marker?.let { "part-number-marker" to it })
            val response = send(HttpMethod.Get, key, query)
            if (response.status.value == 404) return null
            val root = xml(requireOk(response).bodyAsText())
            root.children("Part").forEach {
                parts += S3Part(it.text("PartNumber")!!.toInt(), it.text("ETag")!!.trim('"'), it.text("Size")?.toLongOrNull() ?: 0)
            }
            marker = root.text("NextPartNumberMarker")?.takeIf { root.text("IsTruncated") == "true" }
        } while (marker != null)
        return parts
    }

    // ── copy and delete ──

    /** Copies [sourceKey] to [key] in one call (at most [S3Config.MAX_SINGLE_COPY]), metadata included. */
    suspend fun copy(
        sourceKey: String,
        key: String,
    ): String? {
        S3Keys.requireAddressable(sourceKey)
        S3Keys.requireAddressable(key)
        val response = send(HttpMethod.Put, key, emptyList(), mapOf("x-amz-copy-source" to copySource(sourceKey), "x-amz-metadata-directive" to "COPY"))
        val root = xml(requireOk(response).bodyAsText())
        if (root.tagName == "Error") throw S3Exception("S3 copy of '$sourceKey' failed: ${root.text("Message")}", 200, root.text("Code") ?: "")
        return root.text("ETag")?.trim('"')
    }

    /**
     * Copies [key] onto itself with [headers] in place of its metadata (`x-amz-metadata-directive: REPLACE`, #968): one
     * server-side request, no bytes sent. While [ifMatch] is given, only the version it names is copied
     * (`x-amz-copy-source-if-match`; a 412 is a [RemoteConflictException]). [contentType] rides on the empty body, where the
     * client keeps that header. Answers the copy's ETag and Last-Modified (whole seconds), each null when the answer has none.
     */
    suspend fun copyOntoItself(
        key: String,
        ifMatch: String?,
        headers: Map<String, String>,
        contentType: io.ktor.http.ContentType?,
    ): Pair<String?, Instant?> {
        S3Keys.requireAddressable(key)
        val copyHeaders =
            headers + mapOf("x-amz-copy-source" to copySource(key), "x-amz-metadata-directive" to "REPLACE") +
                listOfNotNull(ifMatch?.let { "x-amz-copy-source-if-match" to "\"$it\"" })
        val body = contentType?.let { type -> { io.ktor.http.content.ByteArrayContent(ByteArray(0), type) } }
        val root = xml(requireOk(send(HttpMethod.Put, key, emptyList(), copyHeaders, body = body), "copy").bodyAsText())
        if (root.tagName == "Error") throw S3Exception("S3 copy of '$key' onto itself failed: ${root.text("Message")}", 200, root.text("Code") ?: "")
        return root.text("ETag")?.trim('"') to root.text("LastModified")?.let(::parseIso)
    }

    /** Deletes [key]; a key that is not there is deleted already. */
    suspend fun delete(key: String) {
        S3Keys.requireAddressable(key)
        val response = send(HttpMethod.Delete, key)
        if (response.status.value != 404) requireOk(response)
    }

    /**
     * Deletes up to 1,000 keys in one call; returns what S3 refused, with its code, message and the call's request id.
     * Every key must be one an XML body can carry ([S3Keys.isXmlSafe]); the caller deletes the others one by one.
     */
    suspend fun deleteMany(keys: List<String>): List<S3DeleteRefusal> {
        require(keys.size <= MAX_BATCH_DELETE)
        require(keys.all(S3Keys::isXmlSafe)) { "a key XML 1.0 cannot carry goes through a single delete" }
        S3Keys.requireAddressable(keys)
        val body =
            keys.joinToString("", "<Delete><Quiet>true</Quiet>", "</Delete>") { "<Object><Key>${escapeXml(it)}</Key></Object>" }.toByteArray(Charsets.UTF_8)
        val response = send(HttpMethod.Post, null, listOf("delete" to ""), mapOf("Content-MD5" to md5Base64(body)), SigV4Signer.sha256Hex(body)) { body }
        val requestId = response.headers["x-amz-request-id"]
        return xml(requireOk(response).bodyAsText()).children("Error").mapNotNull { e ->
            e.text("Key")?.let { S3DeleteRefusal(it, e.text("Code") ?: "", e.text("Message") ?: "", requestId) }
        }
    }

    /** The error a single DELETE of [refusal]'s key would have raised for the same S3 code: a credential code is an authentication failure, anything else that key's own refusal. */
    fun refusalError(refusal: S3DeleteRefusal): Exception {
        val code = refusal.code.ifEmpty { "Unknown" }
        val message = "S3 DELETE of '${refusal.key}' failed ($code): ${truncateErrorBody(refusal.message.ifEmpty { code })}"
        return if (code in CREDENTIAL_CODES) AuthenticationException(message, requestId = refusal.requestId) else S3Exception(message, refusalStatus(code), code, refusal.requestId)
    }

    private fun refusalStatus(code: String): Int =
        when (code) {
            "AccessDenied", "AllAccessDisabled", "ObjectLocked" -> 403
            "InternalError" -> 500
            "SlowDown", "ServiceUnavailable" -> 503
            else -> 400
        }

    /** A presigned GET of [key] valid for [seconds]. */
    fun presign(
        key: String,
        seconds: Long,
    ): String {
        S3Keys.requireAddressable(key)
        val path = path(key)
        return base + path.removePrefix(basePath()) + "?" + signer.presignQuery(config.host, path, seconds).joinToString("&") { "${it.first}=${it.second}" }
    }

    // ── doctor probe ──

    /**
     * The one credential-less request of the doctor's bucket-exposure check (gkrost/unidrive-cli#1221, plan S9): a GET
     * of the bucket's first listing page with no Authorization header at all. The status is the whole answer — 200 says
     * the bucket lists for anyone, 403 says it refuses, anything else is not an answer this check can read; null when
     * the endpoint was not reached. One request, never retried, body unread: the check asks whether the door is open,
     * not what is behind it. A redirect carries the bucket region its answer names, when it does.
     */
    // Whatever fails in the probe, the answer "not an anonymous bucket" swallows it — only a cancellation escapes.
    @Suppress("TooGenericExceptionCaught")
    suspend fun anonymousProbe(): AnonymousProbeAnswer? =
        try {
            val response =
                httpClient.request {
                    url(base.removeSuffix(basePath()) + path(null) + "?list-type=2&max-keys=1")
                    this.method = HttpMethod.Get
                    // No signer call, deliberately: the request goes out with no credentials at all — that is the thing being asked.
                }
            AnonymousProbeAnswer(response.status.value, response.headers["x-amz-bucket-region"])
        } catch (e: CancellationException) {
            // The caller's timeout guard cancels this request; a cancellation is not an answer (review of #1232).
            throw e
        } catch (e: Exception) {
            log.info("the anonymous-bucket probe of {} was not answered: {}", config.host, e::class.simpleName)
            null
        }

    /**
     * The second credential-less request of the doctor (gkrost/unidrive-cli#1233): a HEAD of one known [key] with no
     * Authorization header. A bucket that refuses an anonymous listing can still serve objects (an `s3:GetObject` policy,
     * per-object ACLs); the status says which: 200 anyone can read it, 403 or 404 the door is shut. One request, never
     * retried, no body, never a write. Null when the endpoint was not reached.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun anonymousObjectHead(key: String): AnonymousProbeAnswer? =
        try {
            val response =
                httpClient.request {
                    url(base.removeSuffix(basePath()) + path(key))
                    this.method = HttpMethod.Head
                    // No signer call, as in [anonymousProbe]: the request goes out with no credentials at all.
                }
            AnonymousProbeAnswer(response.status.value, response.headers["x-amz-bucket-region"])
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("the anonymous-object probe of {} was not answered: {}", config.host, e::class.simpleName)
            null
        }

    // ── plumbing ──

    private fun basePath(): String = java.net.URI(base).rawPath ?: ""

    // The encoded path of [key] (or of the bucket), as signed and as sent.
    private fun path(key: String?): String = basePath() + "/" + uriEncode(config.bucket) + (key?.let { "/" + uriEncode(it, keepSlash = true) } ?: "")

    private fun copySource(sourceKey: String): String = "/" + uriEncode(config.bucket) + "/" + uriEncode(sourceKey, keepSlash = true)

    private fun io.ktor.client.request.HttpRequestBuilder.signed(
        method: HttpMethod,
        key: String?,
        query: List<Pair<String, String>>,
        headers: Map<String, String>,
        payloadHash: String,
    ) {
        val path = path(key)
        val queryText = if (query.isEmpty()) "" else "?" + query.joinToString("&") { "${it.first}=${it.second}" }
        url(base.removeSuffix(basePath()) + path + queryText)
        this.method = method
        headers.forEach { (k, v) -> header(k, v) }
        signer.sign(method.value, config.host, path, query, headers, payloadHash).forEach { (k, v) -> header(k, v) }
    }

    private suspend fun send(
        method: HttpMethod,
        key: String?,
        query: List<Pair<String, String>> = emptyList(),
        headers: Map<String, String> = emptyMap(),
        payloadHash: String = SigV4Signer.EMPTY_SHA256,
        watched: WatchedBody? = null,
        body: (() -> Any)? = null,
    ): HttpResponse =
        budget.retrying { corrected, retries ->
            val response =
                if (watched != null) {
                    watchedRequest(watched, method, key, query, headers, payloadHash)
                } else {
                    httpClient.request {
                        signed(method, key, query, headers, payloadHash)
                        if (body != null) setBody(body())
                    }
                }
            if (!corrected && response.status.value == 403 && learnedClockSkew(response, skewBody(response))) {
                // Signed again with the corrected time, once: the loop's one "refresh" is this client's re-sign.
                RetryOutcome.RetryAuth
            } else if (isRetryable(response.status.value) && retries < MAX_ATTEMPTS) {
                val waitMs = backoffMs(response, retries)
                log.warn("S3 answered {} on {} {}; retrying in {} ms", response.status.value, method.value, key?.let { LogPath.of(it) } ?: "(bucket)", waitMs)
                log.debug("S3 answered {} on {} {}; retrying in {} ms", response.status.value, method.value, key ?: "(bucket)", waitMs)
                RetryOutcome.Retry(waitMs, throttle = isThrottle(response.status.value))
            } else {
                if (response.status.isSuccess()) budget.recordSuccess()
                RetryOutcome.Done(response)
            }
        }

    // The error body of a refused request (a HEAD has none). It is read again by the caller when this is no skew: the
    // client keeps a response body it did not stream, so reading it here takes nothing from the caller.
    private suspend fun skewBody(response: HttpResponse): String =
        if (response.call.request.method == HttpMethod.Head) "" else runCatching { response.bodyAsText() }.getOrDefault("")

    /**
     * True when [response] refused the request for its signing time, and the offset to S3's clock is learned from it:
     * the `ServerTime` S3 names in a RequestTimeTooSkewed body, else the response's `Date`. A HEAD has no body to name
     * the code, so for a 403 without one the `Date` alone counts when it is further off than S3 allows.
     */
    private fun learnedClockSkew(
        response: HttpResponse,
        body: String,
    ): Boolean {
        if (response.status.value != 403) return false
        val root = body.takeIf { it.isNotBlank() }?.let { runCatching { xml(it) }.getOrNull() }
        val code = root?.text("Code")
        if (code != null && code != SKEWED_CODE) return false
        val serverTime = root?.text("ServerTime")?.let(::parseIso) ?: response.headers["Date"]?.let(::parseHttpDate) ?: return false
        val offsetMs = serverTime.toEpochMilli() - clock().toEpochMilli()
        if (code == null && kotlin.math.abs(offsetMs - clockOffsetMs) < MAX_SIGNATURE_SKEW_MS) return false
        clockOffsetMs = offsetMs
        log.warn(
            "S3 refused a request signed at this host's time: its clock is {} s {}; later requests are signed with its time",
            kotlin.math.abs(offsetMs) / 1000,
            if (offsetMs > 0) "ahead" else "behind",
        )
        return true
    }

    /** An upload body of [size] bytes, built afresh for every attempt around that attempt's progress record. */
    private class WatchedBody(
        val size: Long,
        val body: (UploadProgress) -> OutgoingContent,
    )

    // A body upload under the write-progress watchdog: S3 is silent until the whole body is in, so the socket timeout
    // cannot tell a slow upload from a stuck one. The watchdog cuts the request when no body byte was written for the
    // idle window, or when S3 did not answer within the response wait after the last byte; the request and socket
    // timeouts are raised to an outer net behind it (the same scheme as the other providers' data-plane PUTs).
    private suspend fun watchedRequest(
        watched: WatchedBody,
        method: HttpMethod,
        key: String?,
        query: List<Pair<String, String>>,
        headers: Map<String, String>,
        payloadHash: String,
    ): HttpResponse {
        val progress = UploadProgress(watched.size)
        val responseWaitMs = UploadTimeoutPolicy.computeResponseWaitMs(watched.size, uploadWatchdog.responseWaitFloorMs)
        val outerLimitMs =
            UploadTimeoutPolicy.computeWatchedOuterLimitMs(
                fileSize = watched.size,
                minThroughputBytesPerSecond = UploadTimeoutPolicy.DEFAULT_MIN_THROUGHPUT_BYTES_PER_SECOND,
                idleWindowMs = uploadWatchdog.idleWindowMs,
                responseWaitMs = responseWaitMs,
            )
        try {
            return withUploadWatchdog(
                progress = progress,
                idleWindowMs = uploadWatchdog.idleWindowMs,
                responseWaitMs = responseWaitMs,
                tickMs = uploadWatchdog.tickMs,
                what = "S3 upload of '${key ?: "(bucket)"}'",
            ) {
                httpClient.request {
                    signed(method, key, query, headers, payloadHash)
                    timeout {
                        requestTimeoutMillis = outerLimitMs
                        socketTimeoutMillis = outerLimitMs
                    }
                    setBody(watched.body(progress))
                }
            }
        } catch (e: UploadWatchdogException) {
            // The message names the object key; the key goes out only as its hash (or at DEBUG).
            log.warn("S3 upload watchdog cut the request ({}: {})", e.javaClass.simpleName, e.reason)
            log.debug("S3 upload watchdog cut the request: {} ({})", e.message, e.reason)
            throw e
        }
    }

    private fun conditionHeaders(
        ifMatch: String?,
        ifNoneMatch: Boolean,
    ): Map<String, String> =
        listOfNotNull(ifMatch?.let { "If-Match" to "\"$it\"" }, ("If-None-Match" to "*").takeIf { ifNoneMatch }).toMap()

    private suspend fun requireOk(
        response: HttpResponse,
        what: String = response.call.request.method.value,
    ): HttpResponse {
        if (response.status.isSuccess()) return response
        throw failure(response, if (response.call.request.method == HttpMethod.Head) "" else response.bodyAsText(), what)
    }

    private fun failure(
        response: HttpResponse,
        body: String,
        what: String,
    ): Exception {
        val root = runCatching { xml(body) }.getOrNull()
        val code = root?.text("Code") ?: response.status.value.toString()
        val message = "S3 $what failed (${response.status.value} $code): ${truncateErrorBody(root?.text("Message") ?: body)}" + digestHint(code)
        val requestId = response.headers["x-amz-request-id"]
        return when {
            // Only the credentials are an authentication failure. A 403 for one object (a policy deny, an object lock,
            // a KMS key one may not use) is that object's refusal: as an AuthenticationException it stopped the whole
            // sync (archive#1063). `authenticate` still treats a 403 on its probe listing as a refused sign-in.
            response.status.value == 401 || (response.status.value == 403 && code in CREDENTIAL_CODES) ->
                AuthenticationException(message, requestId = requestId)
            response.status.value == 412 -> RemoteConflictException(message, requestId = requestId)
            else -> S3Exception(message, response.status.value, code, requestId)
        }
    }

    // A Content-MD5 the body does not match (#570) is not a credential or a policy problem and a later attempt can succeed, so the
    // message says what it is. It is an ordinary failure of the transfer, never a permanent one: the engine sends the file again.
    private fun digestHint(code: String): String =
        when (code) {
            "BadDigest" -> " [the bytes S3 received are not the bytes whose MD5 was sent: the file changed on disk after it was read, or the body was damaged in transit; nothing was stored]"
            "InvalidDigest" -> " [the Content-MD5 header this client sent is not a valid MD5]"
            else -> ""
        }

    private fun isRetryable(status: Int): Boolean = status == 500 || status == 503 || status == 429

    /** The budget's matrix counts only 429/503 as throttles; a 500 retries on the ladder without feeding the storm breaker. */
    private fun isThrottle(status: Int): Boolean = status == 429 || status == 503

    private fun backoffMs(
        response: HttpResponse,
        attempt: Int,
    ): Long {
        val retryAfterMs = parseRetryAfterHeader(response.headers["Retry-After"], responseDateHeader = response.headers["Date"])
        return throttleWaitMs(retryAfterMs, (MIN_WAIT_MS shl attempt).coerceAtMost(MAX_WAIT_MS), MIN_WAIT_MS, MAX_WAIT_MS)
    }

    companion object {
        const val MTIME_HEADER = "x-amz-meta-mtime"

        // The headers of an object besides its user metadata that a copy onto itself with REPLACE must name again (#968).
        // Content-Type is among them; it rides on the request's body ([copyOntoItself]). The SSE-S3 encryption too: a copy
        // that names none takes the bucket's default, which may be none (a KMS or customer key is refused before the copy).
        private val SELF_COPY_HEADERS =
            setOf(
                "content-type", "content-encoding", "content-disposition", "content-language", "cache-control", "expires", "x-amz-storage-class",
                "x-amz-website-redirect-location", "x-amz-server-side-encryption",
            )
        const val MAX_BATCH_DELETE = 1000
        const val MAX_CONCURRENCY = 16
        private const val MAX_ATTEMPTS = 5
        private const val SKEWED_CODE = "RequestTimeTooSkewed"

        // S3 refuses a signature more than 15 minutes from its own clock.
        private const val MAX_SIGNATURE_SKEW_MS = 15L * 60L * 1000L

        // The error codes with which a 403 says "these credentials are no good" (as opposed to "not this object").
        private val CREDENTIAL_CODES =
            setOf(
                "InvalidAccessKeyId",
                "SignatureDoesNotMatch",
                "ExpiredToken",
                "InvalidToken",
                "TokenRefreshRequired",
                "AuthorizationHeaderMalformed",
                "InvalidSecurity",
                "AccessKeyDisabled",
            )
        // The shared one-second throttle floor; the cap stays this client's own.
        private const val MIN_WAIT_MS = 1_000L
        private const val MAX_WAIT_MS = 60_000L

        fun md5Base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(bytes))

        fun md5Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes))

        /**
         * `x-amz-meta-mtime` as rclone writes it: seconds since the epoch, with a fraction. The value is one signed decimal,
         * as [parseEpoch] reads it, so before 1970 the positive nanosecond adjustment is added, not appended (-1 ms is
         * `-0.001000000`); the digits are ASCII in every locale (#1604).
         */
        fun epochText(instant: Instant): String =
            BigDecimal.valueOf(instant.epochSecond).add(BigDecimal.valueOf(instant.nano.toLong(), NANO_SCALE)).toPlainString()

        private const val NANO_SCALE = 9

        private fun parseEpoch(text: String): Instant? =
            text.trim().toBigDecimalOrNull()?.let {
                val seconds = it.toLong()
                Instant.ofEpochSecond(seconds, it.subtract(seconds.toBigDecimal()).movePointRight(9).toLong())
            }

        // Whole seconds on both sources: a listing carries milliseconds while a HEAD's RFC-1123 date cannot, and the
        // engine compares the time it recorded with the listed one — sub-second listing precision made every uploaded
        // file read as remotely changed (#82 D).
        private fun parseIso(text: String): Instant? = runCatching { Instant.parse(text).truncatedTo(ChronoUnit.SECONDS) }.getOrNull()

        private fun parseHttpDate(text: String): Instant? =
            runCatching { ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().truncatedTo(ChronoUnit.SECONDS) }.getOrNull()

        // A literal CR in element text is read back as LF (XML end-of-line handling): a numeric reference survives the parse.
        private fun escapeXml(text: String): String =
            text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;").replace("\r", "&#13;")

        // No DTDs, no external entities: an answer is data, never a reason to fetch anything.
        private val documents =
            DocumentBuilderFactory.newInstance().apply {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                isExpandEntityReferences = false
                isNamespaceAware = false
            }

        fun xml(text: String): Element =
            synchronized(documents) { documents.newDocumentBuilder() }
                .parse(org.xml.sax.InputSource(java.io.StringReader(text)))
                .documentElement

        private fun Element.children(tag: String): List<Element> {
            val nodes = childNodes
            return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }.filter { it.tagName == tag }
        }

        private fun Element.text(tag: String): String? = children(tag).firstOrNull()?.textContent
    }
}

/** The longest a GET body of [declaredBytes] may take: the flat floor, or the time at the floor throughput when that is longer. */
internal fun defaultDownloadBodyTimeoutMs(declaredBytes: Long?): Long = UploadTimeoutPolicy.computeRequestTimeoutMs(declaredBytes ?: 0L)

internal fun s3HttpClient(
    tap: RequestMetricsTap,
    config: S3Config,
    engine: HttpClientEngine?,
    socketTimeoutMs: Long = HttpDefaults.SOCKET_TIMEOUT_MS,
    inFlight: RequestInFlight? = null,
): HttpClient {
    val configure: HttpClientConfig<*>.() -> Unit = {
        install(HttpTimeout) {
            connectTimeoutMillis = HttpDefaults.CONNECT_TIMEOUT_MS
            socketTimeoutMillis = socketTimeoutMs
            requestTimeoutMillis = HttpDefaults.REQUEST_TIMEOUT_MS
        }
        // Every path segment is a bucket or a key, so every one becomes {id}: nothing identifying reaches the metrics.
        // archive#644: the token path's leaf is the profile name; S3 answers x-amz-request-id.
        // gkrost/unidrive-cli#1214: the attempts open now are counted for daemon.status's `requests` object.
        install(RequestId) {
            metrics = tap
            this.inFlight = inFlight
            provider = "s3"
            endpoints = EndpointClassifier(setOf(java.net.URI(config.endpoint).host ?: ""), emptySet())
            profile = config.tokenPath.fileName.toString()
            serverRequestIdHeaders = listOf("x-amz-request-id")
        }
    }
    // S3 is reported to close an idle connection after 3 to 5 s (see IDLE_CONNECTION_SECONDS): the 2 s probe covers that
    // window, which the default's 10 s probe leaves unchecked (gkrost/unidrive-cli#1082, review of #1116).
    return if (engine != null) HttpClient(engine, configure) else unidriveHttpClient(staleProbeAfterIdleMs = 2_000L, configure = configure)
}
