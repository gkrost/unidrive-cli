package org.krost.unidrive

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * The name of the account a profile was signed in to, kept next to the credentials so `profile list` needs no network
 * call. Personal data: callers never log it or write it to the audit log.
 */
object AccountName {
    const val FILE_NAME = "account_name"

    fun read(profileDir: Path): String? =
        try {
            Files.readString(profileDir.resolve(FILE_NAME), Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        } catch (_: IOException) {
            null
        }

    /** Stores [name]; a blank or null [name] removes the file, so an earlier account's name never outlives a new sign-in. */
    fun write(
        profileDir: Path,
        name: String?,
    ) {
        val file = profileDir.resolve(FILE_NAME)
        val clean = name?.trim()?.takeIf { it.isNotEmpty() }
        try {
            if (clean == null) {
                Files.deleteIfExists(file)
            } else {
                Files.createDirectories(profileDir)
                val tmp = Files.createTempFile(profileDir, "$FILE_NAME.", ".tmp")
                Files.writeString(tmp, clean, Charsets.UTF_8)
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (_: IOException) {
            // A sign-in does not fail for this convenience.
        }
    }
}
