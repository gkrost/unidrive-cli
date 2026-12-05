package org.krost.unidrive.io

import java.util.Locale

/**
 * The host operating system, from `os.name` read at the moment of the call (a cached value would miss a test that
 * sets the property after the class loads). Matched with [String.startsWith] on the [Locale.ROOT] lower-case name,
 * so `Darwin` is not Windows, as a `contains("win")` check would say.
 */
object Os {
    fun isWindows(): Boolean = of(System.getProperty("os.name")).isWindows

    fun isMac(): Boolean = of(System.getProperty("os.name")).isMac

    fun isLinux(): Boolean = of(System.getProperty("os.name")).isLinux

    fun of(name: String?): Kind = Kind(name.orEmpty().lowercase(Locale.ROOT))

    class Kind internal constructor(
        private val name: String,
    ) {
        val isWindows: Boolean = name.startsWith("windows")
        val isMac: Boolean = name.startsWith("mac")
        val isLinux: Boolean = name.startsWith("linux")
    }
}
