package org.krost.unidrive.testing

import kotlinx.coroutines.delay
import org.krost.unidrive.CloudProvider

/** How the scripted content host of a resume contract answers a ranged request (#47 item 2, #9). */
enum class RangeReply {
    /** 206 with the rest of the object and a `Content-Range` from the asked offset to the last byte. */
    HONOUR,

    /** 200 with the whole object: a host that ignores Range. */
    WHOLE_BODY,

    /** 206 with the whole object and `Content-Range: bytes 0-<last>/<size>`: a range that starts elsewhere. */
    WRONG_START,

    /** 206 from the asked offset whose `Content-Range` (and body) end one byte before the last: a short range. */
    SHORT_END,
}

/** One answer of the scripted content host: [cut] means the body breaks (a connection reset) after [body]. */
class ScriptedAnswer(
    val status: Int,
    val contentLength: Long,
    val contentRange: String?,
    val body: ByteArray,
    val cut: Boolean,
    /** For a cut body: suspends until the staged partial holds bytes, then the backend resets. Set by [ResumeScript]. */
    val beforeReset: (suspend () -> Unit)? = null,
)

/**
 * The content host of a resume contract, independent of the transport: each provider module turns a [ScriptedAnswer]
 * into a response of its own fake. The first request's body breaks after [breakAt] bytes (its announced length is the
 * whole object); every later request is answered by [reply] when it carries `Range`, and with the whole object when not.
 * [content] is what the host stores (Internxt: the ciphertext), so a Range offset is an offset into it.
 */
class ResumeScript(
    private val content: ByteArray,
    val breakAt: Int,
    private val reply: RangeReply,
) {
    /** The `Range` header of each content request, in order (null: none). */
    val ranges: MutableList<String?> = mutableListOf()

    /** What the suite measures of the staged partial when a request arrives; recorded per request in [stagedAtRequest]. */
    var stagedBytes: () -> Long? = { null }

    /** The bytes the staged partial held when each content request arrived (null: no partial). */
    val stagedAtRequest: MutableList<Long?> = mutableListOf()

    fun answer(range: String?): ScriptedAnswer {
        val n = ranges.size
        ranges += range
        stagedAtRequest += stagedBytes()
        val size = content.size
        if (n == 0) {
            return ScriptedAnswer(200, size.toLong(), null, content.copyOfRange(0, breakAt), cut = true, beforeReset = { awaitStagedBytes { (stagedBytes() ?: 0L) > 0L } })
        }
        val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull() ?: return whole()
        return when (reply) {
            RangeReply.HONOUR -> partial(from, size - 1)
            RangeReply.WHOLE_BODY -> whole()
            RangeReply.WRONG_START -> partial(0, size - 1)
            RangeReply.SHORT_END -> partial(from, size - 2)
        }
    }

    private fun whole() = ScriptedAnswer(200, content.size.toLong(), null, content.copyOf(), cut = false)

    private fun partial(
        from: Int,
        last: Int,
    ) = ScriptedAnswer(206, (last - from + 1).toLong(), "bytes $from-$last/${content.size}", content.copyOfRange(from, last + 1), cut = false)
}

/** A provider wired to a [ResumeScript]: download the item [remoteId] names (at [remotePath]) and expect [expected] (the plaintext, for an encrypting provider). */
class ResumeBackend(
    val provider: CloudProvider,
    val remoteId: String,
    val remotePath: String,
    val expected: ByteArray,
    val script: ResumeScript,
)

/**
 * Suspends until [staged] reports bytes on disk, bounded by [timeoutMs]. The premise of every resume contract is that
 * the broken body left bytes staged ("continues at the staged offset"); a reset that fires before the reader staged
 * anything makes the provider's whole-body re-fetch the correct answer, and the contract under test is not exercised.
 * A blind real-time delay lost that race on a loaded CI runner (the 2026-12-08 `check` run of PR #1379: the Internxt
 * conformance suite failed with a whole-body retry after the reader was starved past the delay), so the scripted host
 * now waits for the premise instead of hoping for it. The bound is a staging-regression bound, not a load allowance:
 * the reader's own path to its first staged byte (dispatch through ktor and the I/O dispatcher) can be starved past a
 * short bound on a loaded runner, and a lapsed premise ends as a whole-body retry the resume contract never meant to
 * allow (#1349: OneDriveDownloadResumeTest threw NullPointerException once, in a full parallel check). On timeout the
 * reset happens anyway: a genuine staging regression fails the contract within the bound instead of hanging the suite.
 */
suspend fun awaitStagedBytes(
    timeoutMs: Long = 45_000L,
    staged: () -> Boolean,
) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (System.nanoTime() < deadline) {
        if (staged()) return
        delay(10)
    }
}
