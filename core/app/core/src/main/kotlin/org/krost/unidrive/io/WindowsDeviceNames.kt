package org.krost.unidrive.io

import java.util.Locale

/**
 * The one list of file names Windows reserves for devices, and the one rule that applies it (local name check, virtual
 * top-level folder names, profile names, OneDrive's pre-upload check). The Windows client mirrors the table in
 * `WindowsNames.cs`.
 *
 * The table is Microsoft's "Naming Files, Paths, and Namespaces": `CON`, `PRN`, `AUX`, `NUL`, `COM0`-`COM9`,
 * `LPT0`-`LPT9`, the superscript forms `COM¹ COM² COM³ LPT¹ LPT² LPT³`, and `CONIN$` / `CONOUT$`. A reserved name stays
 * reserved with an extension (`NUL.txt`).
 *
 * The comparison is case-insensitive on the stem (everything before the first dot) with trailing spaces trimmed
 * first, because Windows drops them when parsing the path (`"NUL .txt"` is the NUL device). A leading space is part
 * of the name, so `" NUL"` is an ordinary file.
 */
public object WindowsDeviceNames {
    private const val SUPERSCRIPT_DIGITS = "¹²³"

    public val NAMES: Set<String> =
        buildSet {
            addAll(listOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$"))
            for (device in listOf("COM", "LPT")) {
                for (digit in '0'..'9') add("$device$digit")
                for (digit in SUPERSCRIPT_DIGITS) add("$device$digit")
            }
        }

    public fun isReserved(component: String): Boolean = component.substringBefore('.').trimEnd(' ').uppercase(Locale.ROOT) in NAMES
}
