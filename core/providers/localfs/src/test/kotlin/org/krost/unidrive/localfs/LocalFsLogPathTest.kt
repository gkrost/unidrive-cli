package org.krost.unidrive.localfs

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `providers` group, localfs): every WARN of the root probes and of the walk names the local
 * path — which here is the cloud path, the profile mirrors the folder one-to-one — only as its `LogPath`
 * hash; the clear path and the I/O error's message stay on the DEBUG line beside each WARN.
 */
class LocalFsLogPathTest {
    private lateinit var rootAccessAppender: ListAppender<ILoggingEvent>
    private lateinit var providerAppender: ListAppender<ILoggingEvent>

    @BeforeTest
    fun setUp() {
        rootAccessAppender = attach(RootAccess::class.java)
        providerAppender = attach(LocalFsProvider::class.java)
    }

    @AfterTest
    fun tearDown() {
        detach(RootAccess::class.java, rootAccessAppender)
        detach(LocalFsProvider::class.java, providerAppender)
    }

    private fun attach(type: Class<*>): ListAppender<ILoggingEvent> {
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        (LoggerFactory.getLogger(type) as Logger).addAppender(appender)
        return appender
    }

    private fun detach(
        type: Class<*>,
        appender: ListAppender<ILoggingEvent>,
    ) {
        (LoggerFactory.getLogger(type) as Logger).detachAppender(appender)
        appender.stop()
    }

    private fun line(
        appender: ListAppender<ILoggingEvent>,
        level: String,
        prefix: String,
    ): String =
        appender.list
            .firstOrNull { it.level.levelStr == level && it.formattedMessage.startsWith(prefix) }
            ?.formattedMessage
            ?: error("no $level starting '$prefix'; got ${appender.list.map { "${it.level}: ${it.formattedMessage}" }}")

    // ── RootAccess: the root the probe cannot create ────────────────────────────────────────

    @Test
    fun `a root that cannot be created warns with the path hash and no clear path`() {
        val base = TestScratch.directory("localfs-logpath")
        val root = Files.createFile(base.resolve("blocker")).resolve("sub")
        try {
            org.krost.unidrive.localfs.RootAccess.validate(root)

            val warn = line(rootAccessAppender, "WARN", "localfs root probe")
            assertFalse(warn.contains("blocker"), warn)
            assertFalse(warn.contains("sub"), warn)
            assertTrue(warn.contains(LogPath.of(root)), warn)
        } finally {
            base.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a root that cannot be created names the path and the message at debug`() {
        val base = TestScratch.directory("localfs-logpath")
        val root = Files.createFile(base.resolve("f")).resolve("sub")
        try {
            org.krost.unidrive.localfs.RootAccess.validate(root)

            val debug = line(rootAccessAppender, "DEBUG", "localfs root probe")
            assertTrue(debug.contains(root.toString()), debug)
        } finally {
            base.toFile().deleteRecursively()
        }
    }

    // ── RootAccess: the root the probe cannot read ──────────────────────────────────────────

    @Test
    fun `a root that cannot be read warns with the path hash and no clear path`() {
        val root = TestScratch.directory("localfs-logpath-read")
        var restore: (() -> Unit)? = null
        try {
            restore = denyRead(root)
            assumeTrue("cannot deny access on this platform/user", restore != null)

            org.krost.unidrive.localfs.RootAccess.validate(root)

            val warn = line(rootAccessAppender, "WARN", "localfs root probe")
            assertFalse(warn.contains(root.toString()), warn)
            assertTrue(warn.contains(LogPath.of(root)), warn)
        } finally {
            restore?.invoke()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a root that cannot be read names the path at debug`() {
        val root = TestScratch.directory("localfs-logpath-read")
        var restore: (() -> Unit)? = null
        try {
            restore = denyRead(root)
            assumeTrue("cannot deny access on this platform/user", restore != null)

            org.krost.unidrive.localfs.RootAccess.validate(root)

            val debug = line(rootAccessAppender, "DEBUG", "localfs root probe")
            assertTrue(debug.contains(root.toString()), debug)
        } finally {
            restore?.invoke()
            root.toFile().deleteRecursively()
        }
    }

    // ── RootAccess: the root the probe cannot write ─────────────────────────────────────────

    @Test
    fun `a root that cannot be written warns with the path hash and no clear path`() {
        val root = TestScratch.directory("localfs-logpath-write")
        var restore: (() -> Unit)? = null
        try {
            restore = denyWrite(root)
            assumeTrue("cannot deny access on this platform/user", restore != null)

            org.krost.unidrive.localfs.RootAccess.validate(root)

            val warn = line(rootAccessAppender, "WARN", "localfs root probe")
            assertFalse(warn.contains(root.toString()), warn)
            assertTrue(warn.contains(LogPath.of(root)), warn)
        } finally {
            restore?.invoke()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a root that cannot be written names the path at debug`() {
        val root = TestScratch.directory("localfs-logpath-write")
        var restore: (() -> Unit)? = null
        try {
            restore = denyWrite(root)
            assumeTrue("cannot deny access on this platform/user", restore != null)

            org.krost.unidrive.localfs.RootAccess.validate(root)

            val debug = line(rootAccessAppender, "DEBUG", "localfs root probe")
            assertTrue(debug.contains(root.toString()), debug)
        } finally {
            restore?.invoke()
            root.toFile().deleteRecursively()
        }
    }

    // ── RootAccess: the ancestor the creatable-under probe cannot write ─────────────────────

    @Test
    fun `a root creatable under nothing warns with both path hashes and no clear path`() {
        val base = TestScratch.directory("localfs-logpath-ancestor")
        val root = base.resolve("missing")
        var restore: (() -> Unit)? = null
        try {
            restore = denyWrite(base)
            assumeTrue("cannot deny access on this platform/user", restore != null)

            org.krost.unidrive.localfs.RootAccess.validate(root, create = false)

            val warn = line(rootAccessAppender, "WARN", "localfs root probe")
            assertFalse(warn.contains(base.toString()), warn)
            assertFalse(warn.contains(root.toString()), warn)
            assertTrue(warn.contains(LogPath.of(root)), warn)
            assertTrue(warn.contains(LogPath.of(base)), warn)
        } finally {
            restore?.invoke()
            base.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a root creatable under nothing names both paths at debug`() {
        val base = TestScratch.directory("localfs-logpath-ancestor")
        val root = base.resolve("missing")
        var restore: (() -> Unit)? = null
        try {
            restore = denyWrite(base)
            assumeTrue("cannot deny access on this platform/user", restore != null)

            org.krost.unidrive.localfs.RootAccess.validate(root, create = false)

            val debug = line(rootAccessAppender, "DEBUG", "localfs root probe")
            assertTrue(debug.contains(root.toString()), debug)
            assertTrue(debug.contains(base.toString()), debug)
        } finally {
            restore?.invoke()
            base.toFile().deleteRecursively()
        }
    }

    // ── LocalFsProvider: the root-seen marker that cannot be recorded ───────────────────────

    @Test
    fun `an unrecordable root marker warns with the marker hash and no clear path`() =
        runTest {
            val base = TestScratch.directory("localfs-logpath-marker")
            val root = Files.createDirectories(base.resolve("root"))
            val marker = Files.createFile(base.resolve("blocker")).resolve("seen")
            try {
                val provider = LocalFsProvider(root, marker)
                provider.authenticate()

                val warn = line(providerAppender, "WARN", "localfs: cannot record that the root was seen")
                assertFalse(warn.contains(marker.toString()), warn)
                assertFalse(warn.contains("blocker"), warn)
                assertTrue(warn.contains(LogPath.of(marker)), warn)
            } finally {
                base.toFile().deleteRecursively()
            }
        }

    @Test
    fun `an unrecordable root marker names the marker at debug`() =
        runTest {
            val base = TestScratch.directory("localfs-logpath-marker")
            val root = Files.createDirectories(base.resolve("root"))
            val marker = Files.createFile(base.resolve("blocker")).resolve("seen")
            try {
                val provider = LocalFsProvider(root, marker)
                provider.authenticate()

                val debug = line(providerAppender, "DEBUG", "localfs: cannot record that the root was seen")
                assertTrue(debug.contains(marker.toString()), debug)
            } finally {
                base.toFile().deleteRecursively()
            }
        }

    // ── LocalFsProvider: the walk that skips an unreadable directory ────────────────────────

    @Test
    fun `a skipped unreadable path warns with the path hash and no clear path`() =
        runTest {
            val root = TestScratch.directory("localfs-logpath-walk")
            val provider = LocalFsProvider(root)
            provider.authenticate()
            Files.writeString(root.resolve("ok.txt"), "readable")
            val locked = Files.createDirectories(root.resolve("locked"))
            Files.writeString(locked.resolve("hidden.txt"), "unreachable")
            val restore = denyRead(locked)
            assumeTrue("this platform cannot deny access to a directory", restore != null)

            try {
                provider.delta(null)

                val warn = line(providerAppender, "WARN", "localfs: skipping unreadable path")
                assertFalse(warn.contains("locked"), warn)
                assertTrue(warn.contains(LogPath.of(locked)), warn)
            } finally {
                restore?.invoke()
                locked.toFile().deleteRecursively()
            }
        }

    @Test
    fun `a skipped unreadable path names the path and the message at debug`() =
        runTest {
            val root = TestScratch.directory("localfs-logpath-walk")
            val provider = LocalFsProvider(root)
            provider.authenticate()
            Files.writeString(root.resolve("ok.txt"), "readable")
            val locked = Files.createDirectories(root.resolve("locked"))
            Files.writeString(locked.resolve("hidden.txt"), "unreachable")
            val restore = denyRead(locked)
            assumeTrue("this platform cannot deny access to a directory", restore != null)

            try {
                provider.delta(null)

                val debug = line(providerAppender, "DEBUG", "localfs: skipping unreadable path")
                assertTrue(debug.contains(locked.toString()), debug)
            } finally {
                restore?.invoke()
                locked.toFile().deleteRecursively()
            }
        }

    @Test
    fun `the enumeration summary warns with a count and no clear paths`() =
        runTest {
            val root = TestScratch.directory("localfs-logpath-summary")
            val provider = LocalFsProvider(root)
            provider.authenticate()
            val locked = Files.createDirectories(root.resolve("locked"))
            val restore = denyRead(locked)
            assumeTrue("this platform cannot deny access to a directory", restore != null)

            try {
                provider.delta(null)

                val warn = line(providerAppender, "WARN", "localfs: enumeration skipped")
                assertFalse(warn.contains("locked"), warn)
            } finally {
                restore?.invoke()
                locked.toFile().deleteRecursively()
            }
        }

    @Test
    fun `the enumeration summary names the skipped paths at debug`() =
        runTest {
            val root = TestScratch.directory("localfs-logpath-summary")
            val provider = LocalFsProvider(root)
            provider.authenticate()
            val locked = Files.createDirectories(root.resolve("locked"))
            val restore = denyRead(locked)
            assumeTrue("this platform cannot deny access to a directory", restore != null)

            try {
                provider.delta(null)

                val debug = line(providerAppender, "DEBUG", "localfs: enumeration skipped")
                assertTrue(debug.contains(locked.toString()), debug)
            } finally {
                restore?.invoke()
                locked.toFile().deleteRecursively()
            }
        }
}
