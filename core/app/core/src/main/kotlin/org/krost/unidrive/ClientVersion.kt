package org.krost.unidrive

/**
 * The version of the running Universal Drive build, announced once by the program's `main` so that provider modules, which do not
 * see the build's generated `BuildInfo`, can tell a provider truthfully which build is talking to it.
 *
 * An embedding host that is not this `main` can call [announce] itself, before it creates its first provider; otherwise
 * providers fall back to their fixed default version.
 */
object ClientVersion {
    const val PROPERTY = FrozenNames.CLIENT_VERSION_PROPERTY

    fun announce(version: String) {
        System.setProperty(PROPERTY, version)
    }

    /** The announced version, or null when no `main` announced one (tests, an embedding host). */
    fun current(): String? = System.getProperty(PROPERTY)?.takeIf { it.isNotBlank() }
}
