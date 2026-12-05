package org.krost.unidrive.io

import java.security.SecureRandom
import java.util.HexFormat

private val hexRandom = SecureRandom()

/**
 * A staging sibling name for a download whose final name is [finalName]: [finalName] + [suffix] when that fits a
 * path component's 255-byte limit (NTFS counts characters, ext4 bytes; UTF-8 bytes is the conservative check for
 * both), otherwise a short `.ud-<8 hex>` + [suffix] in the same folder. The suffix is kept because every sweeper
 * matches on it (`*.unidrive-tmp`, `*.hydrating-*`). A 255-character name cannot be staged as `name + suffix`
 * at all. The random hex keeps concurrent downloads of long-named files into one folder apart.
 */
public fun stagingSiblingName(finalName: String, suffix: String): String {
    val usedBytes = finalName.toByteArray(Charsets.UTF_8).size + suffix.toByteArray(Charsets.UTF_8).size
    return if (usedBytes <= 255) {
        finalName + suffix
    } else {
        val hex = HexFormat.of().formatHex(ByteArray(4) { hexRandom.nextInt(256).toByte() })
        ".ud-$hex$suffix"
    }
}
