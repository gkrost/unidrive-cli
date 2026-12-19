package org.krost.unidrive.hydration

// The longest name NTFS and the common Linux file systems hold, in UTF-16 units.
internal const val MAX_SEGMENT_UTF16_UNITS = 255

/**
 * Whether [path] is a LOGICAL path a verb may take at the IPC boundary. A path is a list of names separated by '/'; a `.` or
 * `..` segment, a control character (NUL included), an empty segment other than that of a leading or trailing slash
 * ("/a//b", "//a") or a segment longer than [MAX_SEGMENT_UTF16_UNITS] (no supported file system holds a longer name) is
 * refused, with invalid_path. "", "/" and "/a/" stay accepted. DEL is a legal name character on NTFS and POSIX file systems
 * and stays accepted. A name the host's file system cannot hold is the verb's own check (mkdir, create and rename refuse it
 * in HydrationImpl).
 */
internal fun isLogicalPath(path: String): Boolean {
    val segments = path.split('/')
    return segments.withIndex().none { (i, segment) ->
        val emptyInside = segment.isEmpty() && i != 0 && i != segments.lastIndex
        emptyInside || segment == "." || segment == ".." || segment.length > MAX_SEGMENT_UTF16_UNITS || segment.any { it < ' ' }
    }
}
