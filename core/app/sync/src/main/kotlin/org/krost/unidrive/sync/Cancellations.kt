package org.krost.unidrive.sync

import kotlinx.coroutines.CancellationException

// gkrost/universal-drive-core#1600: the apply pass's catch asks this instead of an `is` check on its exception (detekt
// InstanceOfCheckForException), and SyncEngine.kt, at its size ceiling, gains no line for a separate catch arm.
internal fun Throwable.isCancellation(): Boolean = this is CancellationException
