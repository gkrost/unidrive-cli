package org.krost.unidrive.cli

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.krost.unidrive.s3.AnonymousProbeAnswer
import org.krost.unidrive.s3.S3Api
import org.krost.unidrive.s3.S3Config
import org.krost.unidrive.sync.ProfileInfo
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.anyAliveFileRemoteId
import java.nio.file.Files
import java.nio.file.Path

// The doctor's two credential-less S3 exposure checks (bucket listing, one object), split out of DoctorCommand.

private val REGION_NAME = Regex("[a-z0-9-]+")

// The region an endpoint names is its own text: printed only when it looks like a region.
private fun regionNote(region: String?): String = region?.takeIf { REGION_NAME.matches(it) }?.let { " ($it)" } ?: ""

/**
 * **Check 8 — Bucket exposure (gkrost/unidrive-cli#1221, plan S9).** S3 profiles only, and the one doctor check
 * that touches the network: one credential-less GET of the bucket's first listing page
 * ([S3Api.anonymousProbe]). A 200 is the finding — the bucket lists for anyone, so the stored keys guard
 * nothing; a 403 is the clean answer; anything else (404 gone, an error page), a redirect to another region,
 * an unreachable endpoint and the 10 s guard's give-up are "not checked", each with its own why. Never writes.
 * Every other provider type contributes no line, so the doctor output of a non-S3 profile stays exactly as it was.
 */
internal fun DoctorCommand.checkBucketExposure(
    answer: DoctorCommand.BucketAnswer,
    bucket: String,
): DoctorCommand.CheckResult {
    val name = "bucket-exposure"
    return when (answer) {
        is DoctorCommand.BucketAnswer.Status ->
            when (answer.code) {
                200 ->
                    DoctorCommand.CheckResult(
                        name,
                        DoctorCommand.Severity.WARN,
                        "the bucket '$bucket' answers a listing with no credentials at all (its policy lets anyone list it; the stored keys guard nothing)",
                        listOf(
                            "close the bucket's public access in the provider's console, then re-run this check:",
                            "a refused (403) answer is the clean state (gkrost/unidrive-cli#1221)",
                        ),
                    )
                403 -> DoctorCommand.CheckResult(name, DoctorCommand.Severity.OK, "the bucket refuses a credential-less listing (403)", emptyList())
                301 ->
                    DoctorCommand.CheckResult(
                        name,
                        DoctorCommand.Severity.OK,
                        "not checked: the bucket answers 301 PermanentRedirect — it lies in another region than the profile says" +
                            regionNote(answer.bucketRegion),
                        emptyList(),
                    )
                else ->
                    DoctorCommand.CheckResult(
                        name,
                        DoctorCommand.Severity.OK,
                        "not checked: the endpoint answered ${answer.code}, which is no exposure answer (a gone bucket, an error page)",
                        emptyList(),
                    )
            }
        DoctorCommand.BucketAnswer.Unreachable -> DoctorCommand.CheckResult(name, DoctorCommand.Severity.OK, "not checked: the endpoint was not reached", emptyList())
        DoctorCommand.BucketAnswer.TimedOut -> DoctorCommand.CheckResult(name, DoctorCommand.Severity.OK, "not checked: no answer within ${DoctorCommand.BUCKET_PROBE_TIMEOUT_MS / 1000} s (the probe waited, then gave up)", emptyList())
    }
}

/** The live wiring of Check 8: the resolved profile's bucket, probed once, blocked. Null for every non-S3 profile. */
internal fun DoctorCommand.bucketExposureCheck(profile: ProfileInfo): DoctorCommand.CheckResult? {
    if (profile.type != "s3") return null
    if (offline) return DoctorCommand.CheckResult("bucket-exposure", DoctorCommand.Severity.OK, "not checked: --offline", emptyList())
    val config = anonymousConfig(profile) ?: return DoctorCommand.CheckResult("bucket-exposure", DoctorCommand.Severity.OK, "not checked: the profile names no bucket", emptyList())
    return checkBucketExposure(probeAnonymously(config) { it.anonymousProbe() }, config.bucket)
}

/**
 * **Check 9 — Object exposure (gkrost/unidrive-cli#1233).** S3 profiles only, the second credential-less probe: one
 * HEAD of an object key the state already knows ([S3Api.anonymousObjectHead]). A bucket that refuses an anonymous
 * listing (Check 8's clean 403) can still serve its objects, by a `s3:GetObject` policy or per-object ACLs. A 200 is
 * the finding; a 403 is clean; a 404 for a key the state knows is clean but odd (the object may be gone since the last
 * sync); anything else, no known key, an unreachable endpoint and the 10 s guard's give-up are "not checked", each
 * with its own why. Never writes. The key is not printed: a doctor report gets pasted into issues.
 */
internal fun DoctorCommand.checkObjectExposure(
    answer: DoctorCommand.BucketAnswer?,
    bucket: String,
    known: DoctorCommand.KnownObject,
): DoctorCommand.CheckResult {
    val name = "object-exposure"
    if (known == DoctorCommand.KnownObject.Unreadable) {
        return DoctorCommand.CheckResult(name, DoctorCommand.Severity.OK, "not checked: the state could not be read (see the state check)", emptyList())
    }
    if (known !is DoctorCommand.KnownObject.Key || answer == null) {
        return DoctorCommand.CheckResult(name, DoctorCommand.Severity.OK, "not checked: no known object (the state has no uploaded file to ask about)", emptyList())
    }
    return when (answer) {
        is DoctorCommand.BucketAnswer.Status ->
            when (answer.code) {
                200 ->
                    DoctorCommand.CheckResult(
                        name,
                        DoctorCommand.Severity.WARN,
                        "an object of the bucket '$bucket' answers a read with no credentials at all (its policy or ACLs let anyone read its objects; the stored keys guard nothing)",
                        listOf(
                            "remove the public read grant (a bucket policy with s3:GetObject on *, or public object ACLs) in the provider's console, then re-run this check:",
                            "a refused (403) answer is the clean state (gkrost/unidrive-cli#1233)",
                        ),
                    )
                403 -> DoctorCommand.CheckResult(name, DoctorCommand.Severity.OK, "one known object (a sample) refuses a credential-less read (403)", emptyList())
                404 ->
                    DoctorCommand.CheckResult(
                        name,
                        DoctorCommand.Severity.OK,
                        "a credential-less read of a known object answers 404: the object is closed to anyone, but either it is gone since the last sync or anyone may list the bucket (see bucket-exposure)",
                        emptyList(),
                    )
                301 ->
                    DoctorCommand.CheckResult(
                        name,
                        DoctorCommand.Severity.OK,
                        "not checked: the bucket answers 301 PermanentRedirect — it lies in another region than the profile says" +
                            regionNote(answer.bucketRegion),
                        emptyList(),
                    )
                else ->
                    DoctorCommand.CheckResult(
                        name,
                        DoctorCommand.Severity.OK,
                        "not checked: the endpoint answered ${answer.code}, which is no exposure answer (an error page)",
                        emptyList(),
                    )
            }
        DoctorCommand.BucketAnswer.Unreachable -> DoctorCommand.CheckResult(name, DoctorCommand.Severity.OK, "not checked: the endpoint was not reached", emptyList())
        DoctorCommand.BucketAnswer.TimedOut -> DoctorCommand.CheckResult(name, DoctorCommand.Severity.OK, "not checked: no answer within ${DoctorCommand.BUCKET_PROBE_TIMEOUT_MS / 1000} s (the probe waited, then gave up)", emptyList())
    }
}

// One live file's remote id (the object key) out of the profile's state.db, read-only.
internal fun knownObjectKey(profileDir: Path): DoctorCommand.KnownObject {
    val stateDb = profileDir.resolve("state.db")
    if (!Files.exists(stateDb)) return DoctorCommand.KnownObject.None
    val db = StateDatabase(stateDb, readOnly = true)
    return try {
        db.initialize()
        db.anyAliveFileRemoteId()?.let { DoctorCommand.KnownObject.Key(it) } ?: DoctorCommand.KnownObject.None
    } catch (_: Exception) {
        DoctorCommand.KnownObject.Unreadable
    } finally {
        db.close()
    }
}

/** The live wiring of Check 9: one known key, one HEAD, blocked. Null for every non-S3 profile. */
internal fun DoctorCommand.objectExposureCheck(
    profile: ProfileInfo,
    profileDir: Path,
): DoctorCommand.CheckResult? {
    if (profile.type != "s3") return null
    if (offline) return DoctorCommand.CheckResult("object-exposure", DoctorCommand.Severity.OK, "not checked: --offline", emptyList())
    val config = anonymousConfig(profile) ?: return DoctorCommand.CheckResult("object-exposure", DoctorCommand.Severity.OK, "not checked: the profile names no bucket", emptyList())
    val known = knownObjectKey(profileDir)
    if (known !is DoctorCommand.KnownObject.Key) return checkObjectExposure(null, config.bucket, known)
    return checkObjectExposure(probeAnonymously(config) { it.anonymousObjectHead(known.key) }, config.bucket, known)
}

// The profile's bucket with empty keys on purpose: the probes carry no credentials, that is the thing being asked.
// The keys the profile stores are never read here (doctor stays read-only over the credential files).
private fun DoctorCommand.anonymousConfig(profile: ProfileInfo): S3Config? {
    val properties = parent.rawProviderToProperties(profile.rawProvider)
    val bucket = properties["bucket"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val region = properties["region"]?.trim()?.takeIf { it.isNotEmpty() } ?: S3Config.DEFAULT_REGION
    val endpoint = properties["endpoint"]?.trim()?.takeIf { it.isNotEmpty() } ?: S3Config.awsEndpoint(region)
    return S3Config(bucket, region, endpoint, accessKey = "", secretKey = "")
}

// One probe, blocked, under the 10 s guard. The probe's null (unreachable) and the guard's null (gave up) are kept apart
// with a sentinel: both surface as null out of withTimeoutOrNull (review of #1232, minor 3).
private fun probeAnonymously(
    config: S3Config,
    probe: suspend (S3Api) -> AnonymousProbeAnswer?,
): DoctorCommand.BucketAnswer =
    runBlocking {
        val notReached = Any()
        val got =
            withTimeoutOrNull(DoctorCommand.BUCKET_PROBE_TIMEOUT_MS) {
                S3Api(config).use { probe(it) ?: notReached }
            }
        when (got) {
            null -> DoctorCommand.BucketAnswer.TimedOut
            notReached -> DoctorCommand.BucketAnswer.Unreachable
            else -> DoctorCommand.BucketAnswer.Status((got as AnonymousProbeAnswer).status, got.bucketRegion)
        }
    }
