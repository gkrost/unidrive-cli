package org.krost.unidrive.localfs

import org.krost.unidrive.FrozenNames

private val STAGING_TAIL = Regex("""\.[0-9a-f]{8}""" + Regex.escape(FrozenNames.STAGING_SUFFIX))
private const val STAGING_TAIL_LENGTH = 22

/**
 * True for a name [LocalFsProvider] stages an upload under: the destination name plus `.<8 hex>.unidrive-tmp`
 * (behind `.ud-<8 hex>` when the destination name is too long). A bare `x.unidrive-tmp` is not one.
 */
internal fun isUploadStagingName(name: String): Boolean =
    name.length > STAGING_TAIL_LENGTH && STAGING_TAIL.matchesAt(name, name.length - STAGING_TAIL_LENGTH)
