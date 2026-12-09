package org.krost.unidrive.engine

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.krost.unidrive.CloudItem
import org.krost.unidrive.ViewKind
import org.krost.unidrive.io.LogPath
import org.slf4j.LoggerFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `engine-core` group): the namespace and view WARN lines name a configured cloud folder name only as
 * its `LogPath` hash — the profile's setting is user data, the same way a cloud path is. Fixed words stay (`the
 * trash`, a wire name, the default name the engine itself picked, which is the same for every install). The clear
 * names stay on the DEBUG lines beside the WARN lines. The tests run on whatever key the process holds, which is
 * enough to prove the hash within one process.
 */
class NamespaceNamesLogPathTest {
    private val trashLogger = LoggerFactory.getLogger(TrashNamespace::class.java) as Logger
    private val viewLogger = LoggerFactory.getLogger("view-namespaces-logpath-test") as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeTest
    fun setUp() {
        appender.start()
    }

    @AfterTest
    fun tearDown() {
        appender.stop()
    }

    private fun warn(): String = appender.list.first { it.level == Level.WARN }.formattedMessage

    private fun debug(): String = appender.list.first { it.level == Level.DEBUG }.formattedMessage

    private fun attach(logger: Logger) {
        appender.list.clear()
        logger.addAppender(appender)
    }

    private fun detach(logger: Logger) = logger.detachAppender(appender)

    private fun item(
        id: String,
        path: String,
        isFolder: Boolean = false,
        trashed: Boolean = false,
    ): CloudItem =
        CloudItem(
            id = id,
            name = path.substringAfterLast('/'),
            path = path,
            size = if (isFolder) 0 else 7,
            isFolder = isFolder,
            modified = null,
            created = null,
            hash = null,
            mimeType = null,
            trashed = trashed,
        )

    // ---- PlacedNamespace: an unusable configured name, and a live item that takes it ----

    @Test
    fun `an unusable trash name warns with the asked name hashed`() {
        attach(trashLogger)
        try {
            TrashNamespace(configuredName = "not/a/name", log = trashLogger)

            val warn = warn()
            assertTrue(warn.contains(LogPath.of("not/a/name")), warn)
            assertFalse(warn.contains("not/a/name"), warn)
            assertTrue(warn.contains("trash_folder_name"), warn)
        } finally {
            detach(trashLogger)
        }
    }

    @Test
    fun `an unusable trash name logs the asked name at debug`() {
        attach(trashLogger)
        try {
            TrashNamespace(configuredName = "not/a/name", log = trashLogger)

            assertTrue(debug().contains("not/a/name"))
        } finally {
            detach(trashLogger)
        }
    }

    @Test
    fun `a live item with the trash's name warns with both names hashed`() {
        val trash = TrashNamespace(configuredName = "Bin", ignoreCase = false)
        // The first page carries a trashed item, so the root's place is worked out; the second brings the live item.
        trash.place(listOf(item("t", "/Old/x.txt", trashed = true))) { emptyList() }
        attach(trashLogger)
        try {
            trash.place(listOf(item("p", "/Bin", isFolder = true))) { emptyList() }

            val warn = warn()
            assertTrue(warn.contains(LogPath.of("Bin")), warn)
            assertFalse(warn.contains("Bin"), warn)
            assertTrue(warn.contains(LogPath.of("Bin (2)")), warn)
            assertFalse(warn.contains("Bin (2)"), warn)
            assertTrue(warn.contains("the trash"), warn)
        } finally {
            detach(trashLogger)
        }
    }

    @Test
    fun `a live item with the trash's name logs the clear names at debug`() {
        val trash = TrashNamespace(configuredName = "Bin", ignoreCase = false)
        trash.place(listOf(item("t", "/Old/x.txt", trashed = true))) { emptyList() }
        attach(trashLogger)
        try {
            trash.place(listOf(item("p", "/Bin", isFolder = true))) { emptyList() }

            val debug = debug()
            assertTrue(debug.contains("Bin (2)"), debug)
        } finally {
            detach(trashLogger)
        }
    }

    // ---- ViewNamespaces: an unusable configured name, and a live item that takes it ----

    private fun views(
        spec: ViewSpec,
        known: () -> Collection<String> = { emptyList() },
    ): ViewNamespaces = ViewNamespaces(listOf(spec), known, false, viewLogger)

    @Test
    fun `an unusable view name warns with the asked name hashed`() {
        attach(viewLogger)
        try {
            views(ViewSpec(ViewKind.RECENTS, "no/slash", limit = 10))

            val warn = warn()
            assertTrue(warn.contains(LogPath.of("no/slash")), warn)
            assertFalse(warn.contains("no/slash"), warn)
            assertTrue(warn.contains("recents_folder_name"), warn)
        } finally {
            detach(viewLogger)
        }
    }

    @Test
    fun `an unusable view name logs the asked name at debug`() {
        attach(viewLogger)
        try {
            views(ViewSpec(ViewKind.RECENTS, "no/slash", limit = 10))

            assertTrue(debug().contains("no/slash"))
        } finally {
            detach(viewLogger)
        }
    }

    @Test
    fun `a live top-level item with the view's name warns with both names hashed`() {
        attach(viewLogger)
        try {
            views(ViewSpec(ViewKind.RECENTS, "Recent", limit = 10), known = { listOf("Recent") }).rootPath(ViewKind.RECENTS)

            val warn = warn()
            assertTrue(warn.contains(LogPath.of("Recent")), warn)
            assertFalse(warn.contains("Recent"), warn)
            assertTrue(warn.contains(LogPath.of("Recent (2)")), warn)
            assertFalse(warn.contains("Recent (2)"), warn)
        } finally {
            detach(viewLogger)
        }
    }

    @Test
    fun `a live top-level item with the view's name logs the clear names at debug`() {
        attach(viewLogger)
        try {
            views(ViewSpec(ViewKind.RECENTS, "Recent", limit = 10), known = { listOf("Recent") }).rootPath(ViewKind.RECENTS)

            assertTrue(debug().contains("Recent (2)"))
        } finally {
            detach(viewLogger)
        }
    }

    @Test
    fun `a view name nobody contests is logged nowhere`() {
        attach(viewLogger)
        try {
            views(ViewSpec(ViewKind.RECENTS, "Recent", limit = 10)).rootPath(ViewKind.RECENTS)

            assertEquals(emptyList(), appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage })
        } finally {
            detach(viewLogger)
        }
    }
}
