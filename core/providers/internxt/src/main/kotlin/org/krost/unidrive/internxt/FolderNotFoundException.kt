package org.krost.unidrive.internxt

import org.krost.unidrive.RemoteItemNotFoundException

/**
 * The path walk of [InternxtProvider] listed a folder successfully and the next segment of the path was not among its
 * live child folders: a positive proof that the folder [missingFolder] (and everything below it) does not exist in the
 * cloud now. Never raised for a listing that failed. The message keeps the walk's long-standing wording
 * (`Folder not found: <segment> in <path>`), which callers outside this module still match.
 */
internal class FolderNotFoundException(
    segment: String,
    path: String,
    /** The path of the first folder of [path] that the walk did not find. */
    val missingFolder: String,
) : RemoteItemNotFoundException("Folder not found: $segment in $path")
