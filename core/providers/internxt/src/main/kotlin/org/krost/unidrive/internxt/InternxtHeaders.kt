package org.krost.unidrive.internxt

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.http.ContentType

/**
 * Shared Internxt header block. Every authenticated Internxt call sets
 * `internxt-client` and `internxt-version` plus `Accept: application/json`.
 *
 * The client name is the fixed [InternxtConfig.CLIENT_NAME]; `x-internxt-desktop-header` is never sent (unidrive has
 * no such token). The version is the build's own; `INTERNXT_CLIENT_VERSION` overrides it as an escape hatch.
 *
 * Callers that also need authorization (Bearer JWT for the main API,
 * legacy basic auth for the bridge) apply their own `Authorization`
 * header alongside this helper — see `InternxtApiService.applyAuth`
 * for the canonical Bearer pattern.
 */
internal fun HttpRequestBuilder.applyInternxtHeaders(config: InternxtConfig) {
    header("internxt-client", InternxtConfig.CLIENT_NAME)
    header("internxt-version", config.clientVersion)
    accept(ContentType.Application.Json)
}
