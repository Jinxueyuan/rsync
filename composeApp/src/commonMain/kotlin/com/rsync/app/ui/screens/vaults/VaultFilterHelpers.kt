package com.rsync.app.ui.screens.vaults

import com.rsync.shared.protocol.VaultDto

/** Filter modes for the user's spaces list. */
internal enum class VaultStatusFilter { ALL, OPEN, CLOSED }

/** Sort orders for the user's spaces list. */
internal enum class VaultSortOrder { NAME_ASC, USED_DESC, FILES_DESC }

/** Filters and sorts [vaults] by name substring, open/closed status, and [sortOrder]. */
internal fun filterAndSortVaults(
    vaults: List<VaultDto>,
    openVaultIds: Set<String>,
    query: String,
    filter: VaultStatusFilter,
    sortOrder: VaultSortOrder
): List<VaultDto> {
    val needle = query.trim()
    val filtered = vaults.filter { vault ->
        val isOpen = vault.id in openVaultIds
        val matchesStatus = when (filter) {
            VaultStatusFilter.ALL -> true
            VaultStatusFilter.OPEN -> isOpen
            VaultStatusFilter.CLOSED -> !isOpen
        }
        matchesStatus && (needle.isEmpty() || vault.name.contains(needle, ignoreCase = true))
    }
    return when (sortOrder) {
        VaultSortOrder.NAME_ASC -> filtered.sortedBy { it.name.lowercase() }
        VaultSortOrder.USED_DESC -> filtered.sortedWith(
            compareByDescending<VaultDto> { it.usedBytes }.thenBy { it.name.lowercase() }
        )
        VaultSortOrder.FILES_DESC -> filtered.sortedWith(
            compareByDescending<VaultDto> { it.fileCount }.thenBy { it.name.lowercase() }
        )
    }
}
