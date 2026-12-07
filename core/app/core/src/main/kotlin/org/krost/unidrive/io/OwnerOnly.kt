package org.krost.unidrive.io

import java.io.IOException
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission

/**
 * Makes a folder or file reachable by the current user only, set explicitly rather than inherited.
 *
 * - POSIX: folder `rwx------`, file `rw-------` (through [setPosixPermissionsIfSupported]).
 * - Windows: a protected DACL granting full control to the current user, SYSTEM and Administrators only. On a
 *   folder the entries are inheritable, and existing descendants are restricted explicitly because a parent's
 *   DACL does not remove an explicit grant or a protected DACL on a child. A descendant removed during the walk
 *   is skipped; the folder itself must remain.
 *
 * Idempotent ([Outcome.Unchanged] when already set), so callers can apply it at every start. A failure is
 * returned, never swallowed; [requireDirectory] and [requireFile] throw it.
 */
public object OwnerOnly {
    public sealed interface Outcome {
        public data object Changed : Outcome

        public data object Unchanged : Outcome

        public data class Unsupported(
            val reason: String,
        ) : Outcome

        public data class Failed(
            val reason: String,
        ) : Outcome

        public val restricted: Boolean get() = this === Changed || this === Unchanged
    }

    private val ownerDirectory =
        setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
    private val ownerFile = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)

    public fun restrictDirectory(dir: Path): Outcome = restrict(dir, directory = true)

    // Test seam: [beforeEntry] runs for each entry below [dir] after it was listed and before its permissions are touched (Windows only).
    internal fun restrictDirectory(
        dir: Path,
        beforeEntry: (Path) -> Unit,
    ): Outcome = restrict(dir, directory = true, beforeEntry)

    public fun restrictFile(file: Path): Outcome = restrict(file, directory = false)

    public fun requireDirectory(dir: Path): Outcome = restrictDirectory(dir).also { requireRestricted(dir, it) }

    public fun requireFile(file: Path): Outcome = restrictFile(file).also { requireRestricted(file, it) }

    /**
     * Null when the owner of [path] is acceptable for a folder for this user alone; otherwise why not.
     * Windows: the current user, or Administrators when this process is an administrator (an elevated process
     * makes Administrators the owner of what it creates). POSIX: the current uid. Throws [IOException] if unreadable.
     */
    public fun ownerProblem(path: Path): String? {
        if (isWindows(path)) {
            val owner = WindowsSecurity.read(path).ownerSid
            val user = WindowsSecurity.currentUserSid
            if (owner.equals(user, ignoreCase = true)) return null
            return if (windowsOwnerAccepted(owner, user, WindowsSecurity.processIsAdministrator)) {
                null
            } else {
                val ownership = "it is owned by $owner, not by the current user $user"
                if (owner.equals(WindowsSecurity.ADMINISTRATORS_SID, ignoreCase = true)) {
                    "$ownership. Set the profile folder's owner to the current user before starting without elevation"
                } else {
                    ownership
                }
            }
        }
        val owner = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int
        val uid = posixUid()
        return if (owner == uid) null else "it is owned by uid $owner, not by uid $uid"
    }

    // Built once, not per call.
    private val getuid: java.lang.invoke.MethodHandle by lazy {
        val linker = Linker.nativeLinker()
        linker.downcallHandle(
            linker.defaultLookup().find("getuid").orElseThrow { IOException("getuid not found") },
            FunctionDescriptor.of(ValueLayout.JAVA_INT),
        )
    }

    public fun posixUid(): Int = getuid.invoke() as Int

    internal fun windowsOwnerAccepted(
        ownerSid: String,
        userSid: String,
        processIsAdministrator: Boolean,
    ): Boolean =
        ownerSid.equals(userSid, ignoreCase = true) ||
            (ownerSid.equals(WindowsSecurity.ADMINISTRATORS_SID, ignoreCase = true) && processIsAdministrator)

    // `SY` is SYSTEM, `BA` Administrators, `FA` full control.
    internal fun ownerOnlySddl(
        userSid: String,
        directory: Boolean,
    ): String {
        val inherit = if (directory) "OICI" else ""
        return "D:P" + listOf(userSid, "SY", "BA").joinToString("") { "(A;$inherit;FA;;;$it)" }
    }

    // Both as Windows writes SDDL back. An inherited entry carries the `ID` flag and so never matches.
    internal fun daclIsOwnerOnly(
        current: String,
        desired: String,
    ): Boolean {
        val flags = current.substringAfter("D:", "").substringBefore('(')
        return 'P' in flags && aces(current) == aces(desired)
    }

    private val ACES = Regex("""\(([^()]*)\)""")
    private fun aces(dacl: String): Set<String> = ACES.findAll(dacl).map { it.groupValues[1] }.toSet()

    private fun requireRestricted(
        path: Path,
        outcome: Outcome,
    ) {
        val reason =
            when (outcome) {
                is Outcome.Failed -> outcome.reason
                is Outcome.Unsupported -> outcome.reason
                else -> return
            }
        throw IOException("Could not restrict $path to the current user: $reason")
    }

    private fun isWindows(path: Path): Boolean =
        path.fileSystem == FileSystems.getDefault() &&
            Os.isWindows()

    private fun restrict(
        path: Path,
        directory: Boolean,
        beforeEntry: (Path) -> Unit = {},
    ): Outcome =
        try {
            if (isWindows(path)) restrictWindows(path, directory, beforeEntry) else restrictPosix(path, directory)
        } catch (e: Exception) {
            Outcome.Failed(e.message ?: e.javaClass.name)
        } catch (e: LinkageError) {
            Outcome.Failed(e.message ?: e.javaClass.name)
        }

    private fun restrictPosix(
        path: Path,
        directory: Boolean,
    ): Outcome {
        val view =
            Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
                ?: return Outcome.Unsupported("no POSIX permissions or Windows ACLs on ${path.fileSystem}")
        if (view.readAttributes().permissions() == (if (directory) ownerDirectory else ownerFile)) return Outcome.Unchanged
        setPosixPermissionsIfSupported(path, ownerRwx = directory)
        return Outcome.Changed
    }

    private val desiredDirectoryDacl by lazy {
        WindowsSecurity.canonicalDacl(ownerOnlySddl(WindowsSecurity.currentUserSid, directory = true))
    }
    private val desiredFileDacl by lazy {
        WindowsSecurity.canonicalDacl(ownerOnlySddl(WindowsSecurity.currentUserSid, directory = false))
    }

    private fun restrictWindows(
        path: Path,
        directory: Boolean,
        beforeEntry: (Path) -> Unit,
    ): Outcome {
        var changed = false
        fun restrictEntry(entry: Path, attrs: BasicFileAttributes) {
            if (attrs.isSymbolicLink || (attrs.isOther && !WindowsSecurity.isUnixSocket(entry))) {
                throw IOException("Refusing to restrict a link or junction: $entry")
            }
            val outcome = restrictWindowsPath(entry, attrs.isDirectory)
            requireRestricted(entry, outcome)
            if (outcome == Outcome.Changed) changed = true
        }
        // Another process may remove an entry between listing and use (the IPC folder is shared by all profiles'
        // daemons). Such an entry is done; any other error still fails, as does removal of the folder itself.
        fun removedMeanwhile(entry: Path, e: IOException): Boolean =
            e is NoSuchFileException && entry != path && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)

        restrictEntry(path, Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS))
        if (directory) {
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir == path) return FileVisitResult.CONTINUE
                    try {
                        beforeEntry(dir)
                        restrictEntry(dir, attrs)
                    } catch (e: NoSuchFileException) {
                        if (removedMeanwhile(dir, e)) return FileVisitResult.SKIP_SUBTREE
                        throw e
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    try {
                        beforeEntry(file)
                        restrictEntry(file, attrs)
                    } catch (e: NoSuchFileException) {
                        if (!removedMeanwhile(file, e)) throw e
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                    if (removedMeanwhile(file, exc)) FileVisitResult.CONTINUE else throw exc

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult =
                    if (exc == null || removedMeanwhile(dir, exc)) FileVisitResult.CONTINUE else throw exc
            })
        }
        return if (changed) Outcome.Changed else Outcome.Unchanged
    }

    private fun restrictWindowsPath(
        path: Path,
        directory: Boolean,
    ): Outcome {
        val desired = if (directory) desiredDirectoryDacl else desiredFileDacl
        if (daclIsOwnerOnly(WindowsSecurity.read(path).dacl, desired)) return Outcome.Unchanged
        WindowsSecurity.setProtectedDacl(path, desired)
        val after = WindowsSecurity.read(path).dacl
        return if (daclIsOwnerOnly(after, desired)) Outcome.Changed else Outcome.Failed("the DACL reads back as $after")
    }
}
