package org.krost.unidrive.cli

import org.krost.unidrive.CloudProvider
import org.krost.unidrive.ProviderFactory
import org.krost.unidrive.sync.ConfigValueException
import java.nio.file.Path

/**
 * [ProviderFactory.create] for the profile [profileName], with a value the factory refuses (an IllegalArgumentException, such as an
 * out-of-range OneDrive `upload_fragment_mb` or Internxt `upload_chunk_mb`) reported as a [ConfigValueException], which exits 78.
 * create only builds the provider from the profile's values (no I/O), so such a refusal is a configuration error: exit 1 would
 * make the shipped units' Restart=on-failure loop on a typo.
 */
internal fun ProviderFactory.createRefusingBadValues(
    profileName: String,
    properties: Map<String, String?>,
    tokenPath: Path,
): CloudProvider =
    try {
        create(properties, tokenPath)
    } catch (e: IllegalArgumentException) {
        throw e as? ConfigValueException ?: ConfigValueException("[providers.$profileName] ${e.message ?: "invalid profile value"}")
    }
