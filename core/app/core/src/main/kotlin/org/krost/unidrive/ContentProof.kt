package org.krost.unidrive

/**
 * The outcome of a proof, made WITHOUT downloading the cloud copy, that a local file does or does not hold the
 * bytes of a cloud item ([CloudProvider.contentMatchesLocal]).
 *
 * [same] is true only when a real comparison found the two equal (a content hash or the provider's own checksum
 * matched), false only when one found them different (a comparable hash did not match, the sizes differ). "No
 * proof possible" is never a [ContentProof]: the provider answers null and the caller falls back to a download
 * and a byte compare.
 *
 * [method] names how the answer was reached; it carries no hash and no key material.
 */
data class ContentProof(
    val same: Boolean,
    val method: String,
)
