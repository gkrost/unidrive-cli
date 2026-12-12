package org.krost.unidrive.sync

import org.krost.unidrive.FrozenNames

/**
 * The default exclude patterns of the engine, home of [SyncConfig.DEFAULT_EXCLUDE_PATTERNS] (#265 E1): the remote
 * operation guard of the shared core has to accept the same set the mirror engine excludes, and the mirror's
 * configuration module is out of its reach.
 */
object DefaultExcludePatterns {
    /**
     * Patterns excluded from sync for every profile, before any user
     * (TOML global / per-provider / CLI --exclude) patterns. Consolidates
     * the unidrive-internal excludes (formerly hardcoded in SyncEngine)
     * with desktop/OS/editor junk that must never reach the cloud.
     * Matched by Reconciler.matchesGlob (handles **&#47;, *, ?, and
     * escapes other chars incl. dollar-sign).
     */
    val PATTERNS: List<String> = listOf(
        // unidrive-internal
        "/${FrozenNames.TRASH_DIR_NAME}/**",
        "/${FrozenNames.VERSIONS_DIR_NAME}/**",
        // version-control metadata directories (whole subtree, at any depth).
        // The `**/.git/**` form matches both the directory itself (preVisit
        // SKIP_SUBTREE) and every nested object, so a checked-out repo under
        // the sync root never enters a plan (issue: .git uploaded in full).
        "**/.git/**",  // Git
        "**/.svn/**",  // Subversion
        "**/.hg/**",   // Mercurial
        "**/.bzr/**",  // Bazaar
        // desktop / OS / editor junk
        "**/.directory.lock", // KDE Dolphin
        "**/.DS_Store",       // macOS
        "**/._*",             // macOS AppleDouble
        "**/Thumbs.db",       // Windows
        "**/ehthumbs.db",     // Windows
        "**/desktop.ini",     // Windows
        "**/~\$*",            // MS Office lock files
        "**/*.part",          // partial downloads
        "**/*.crdownload",    // Chrome partial download
        "**/*.swp",           // vim swap
        "**/*.swx",           // vim swap
        "**/*.tmp",           // generic temp
        "**/*${FrozenNames.STAGING_SUFFIX}",  // a provider's staging file of a download (also .ud-<hex>.unidrive-tmp), archive#1049 X2
        "**/*${FrozenNames.DOWNLOAD_STAGING_INFIX}*", // the tracking engine's staging file of a download (.<name>.unidrive-download-<uuid>), #100
        "**/*~",              // generic backup
        // #757; kept in step with IgnoreDefaults.CONTENT (IgnoreTreeTest asserts the same set)
        "**/ehthumbs_vista.db",      // Windows
        "**/IconCache.db",           // Windows
        "**/Thumbs.db:encryptable",  // Windows
        "**/\$RECYCLE.BIN/**",       // Windows, at a volume root
        "**/System Volume Information/**", // Windows, at a volume root
        "**/.~lock.*#",              // LibreOffice lock files
        "**/.Spotlight-V100/**",     // macOS
        "**/.Trashes/**",            // macOS
        "**/.fseventsd/**",          // macOS
        "**/.TemporaryItems/**",     // macOS
        "**/.AppleDouble/**",        // macOS
        "**/Icon\r",                 // macOS custom folder icon
    )
}
