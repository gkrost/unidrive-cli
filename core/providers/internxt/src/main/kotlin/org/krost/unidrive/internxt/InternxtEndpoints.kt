package org.krost.unidrive.internxt

import org.krost.unidrive.http.EndpointClassifier

/**
 * The words of the Internxt drive gateway and bridge this client calls; any other path segment is an identifier (a folder
 * or file uuid, a bucket, a file id) and becomes `{id}` in an endpoint class (see [EndpointClassifier]). Shard uploads and
 * downloads go to pre-signed URLs on other hosts and are `external`.
 */
internal object InternxtEndpoints {
    private val literals =
        setOf(
            "drive", "folders", "files", "content", "v2", "meta", "sync", "storage", "trash", "add", "users", "usage", "limit",
            "limits", "auth", "login", "access", "refresh", "buckets", "info", "start", "finish", "sharings", "recents", "favorites",
            "backup", "deviceAsFolder",
        )

    val classifier =
        classifierFor(
            seamHost = InternxtConfig.seamLoopbackHost(System.getenv("INTERNXT_API_URL")),
            bridgeSeamHost = InternxtConfig.bridgeSeamLoopbackHost(System.getenv("INTERNXT_BRIDGE_URL")),
        )

    /**
     * [seamHost] is the loopback host the `INTERNXT_API_URL` test seam points the requests at (issue #22), or null.
     * The seam's requests then carry that host and must still be classified by path, so it joins the API hosts.
     * [bridgeSeamHost] is the same for the `INTERNXT_BRIDGE_URL` seam.
     */
    internal fun classifierFor(
        seamHost: String?,
        bridgeSeamHost: String? = null,
    ): EndpointClassifier =
        EndpointClassifier(
            apiHosts = setOf(java.net.URI(InternxtConfig.API_BASE_URL).host, "api.internxt.com") + setOfNotNull(seamHost, bridgeSeamHost),
            literals = literals,
        )
}
