package org.krost.unidrive.onedrive

import org.krost.unidrive.SkippedEntries
import org.krost.unidrive.onedrive.model.DriveItem
import org.slf4j.Logger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class OneDriveListing(
    private val includeShared: Boolean,
    private val log: Logger,
) {
    private val vaultSkips = AtomicLong()
    private val packageSkips = AtomicLong()
    private val remoteItemSkips = AtomicLong()
    private val loggedVault = AtomicBoolean()
    private val loggedShortcut = AtomicBoolean()
    private val loggedPackageIds = ConcurrentHashMap.newKeySet<String>()

    fun skippedEntries(): SkippedEntries = SkippedEntries(vaultSkips.get(), packageSkips.get(), remoteItemSkips.get())

    fun visibleItem(item: DriveItem): DriveItem? {
        // The engine still needs tombstones for tracked items.
        if (item.deleted != null || item.removed != null) return item
        if (item.isRemoteItemOnly) {
            if (!includeShared) {
                remoteItemSkips.incrementAndGet()
                val name = item.name ?: "(unnamed)"
                if (loggedShortcut.compareAndSet(false, true)) {
                    log.info("Skipping shortcut item (include_shared is off): {}", name)
                } else {
                    log.debug("Skipping shortcut item (include_shared is off): {}", name)
                }
                return null
            }
            val remote = checkNotNull(item.remoteItem)
            // Use the target's facets and keep the shortcut's own identity and placement.
            return item.copy(size = if (item.size == 0L) remote.size ?: 0L else item.size, folder = remote.folder, file = remote.file)
        }
        if (item.isPersonalVault) {
            vaultSkips.incrementAndGet()
            val name = item.name ?: "(unnamed)"
            if (loggedVault.compareAndSet(false, true)) {
                log.info("Skipping Personal Vault entry (protected): {}", name)
            } else {
                log.debug("Skipping Personal Vault entry (protected): {}", name)
            }
            return null
        }
        val packageFacet = item.packageFacet ?: return item
        packageSkips.incrementAndGet()
        val type = packageFacet.type ?: "unknown type"
        if (loggedPackageIds.add(item.id)) {
            log.info("Skipping OneDrive package {} ({}): not a file or a folder", item.id, type)
        } else {
            log.debug("Skipping OneDrive package {} ({})", item.id, type)
        }
        return null
    }
}
