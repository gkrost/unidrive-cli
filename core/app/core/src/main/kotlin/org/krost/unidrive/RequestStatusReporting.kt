package org.krost.unidrive

import org.krost.unidrive.http.RequestStatusSnapshot

/**
 * The provider's own account of its HTTP requests, for daemon.status's `requests` object: the calls in flight per
 * endpoint class with the age of the oldest, and the free slots of each throttle budget. A provider whose HTTP
 * layer cannot account for its calls does not implement this, and the daemon leaves the field out.
 */
interface RequestStatusReporting {
    /** A reading taken now; never blocks, never identifies a call. */
    fun requestStatus(): RequestStatusSnapshot
}
