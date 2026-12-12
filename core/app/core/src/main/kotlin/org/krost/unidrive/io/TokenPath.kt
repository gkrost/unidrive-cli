package org.krost.unidrive.io

import org.krost.unidrive.FrozenNames
import java.nio.file.Path
import java.nio.file.Paths

/** Default per-profile token directory: `$HOME/.config/unidrive/<providerId>`. `XDG_CONFIG_HOME` is deliberately not honoured. */
fun defaultTokenPath(providerId: String): Path {
    val home = System.getenv("HOME") ?: System.getProperty("user.home")
    return Paths.get(home, ".config", FrozenNames.DATA_DIR_NAME, providerId)
}
