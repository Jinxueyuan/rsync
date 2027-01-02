package com.rsync.shared.app

import com.rsync.shared.platformName
import com.rsync.shared.protocol.VaultDto
import com.rsync.shared.SecureStore
import java.io.File

/**
 * Validates candidate local sync root folders for a vault.
 *
 * Rejects blank/relative paths, existing non-directories, filesystem /
 * home / system roots (and anything inside a system tree outside the
 * user's home), the app's own data dir (~/.rsync), and any overlap or
 * nesting with another vault's root (saved, in state, or its default).
 */
internal object VaultRootValidator {
    private val SYSTEM_ROOTS = listOf(
        "/etc", "/usr", "/bin", "/sbin", "/var", "/boot", "/dev",
        "/proc", "/sys", "/System", "/Library", "/private", "/opt",
        "/data", "/system",
        "c:\\windows", "c:\\program files", "c:\\program files (x86)",
        "c:\\programdata", "c:\\users"
    )

    // Shared-storage roots themselves are unsafe, but a folder inside
    // them (e.g. /storage/emulated/0/rsync) is a normal user choice on
    // Android, so these are exact matches only.
    private val EXACT_UNSAFE_ROOTS = setOf("/storage/emulated/0", "/sdcard")

    fun canonicalPath(file: File): String {
        val path = try {
            file.canonicalFile.path
        } catch (_: Exception) {
            file.absoluteFile.normalize().path
        }
        // Windows paths are case-insensitive; compare folded there.
        return if (platformName() == "windows") path.lowercase() else path
    }

    fun isSameOrInside(path: String, ancestor: String): Boolean =
        path == ancestor || path.startsWith(ancestor.trimEnd('/', '\\') + File.separator)

    fun overlaps(a: String, b: String): Boolean =
        isSameOrInside(a, b) || isSameOrInside(b, a)

    suspend fun validateVaultRoot(
        vaultId: String,
        rawPath: String,
        vaults: List<VaultDto>,
        folderPaths: Map<String, String>,
        secure: SecureStore
    ): File {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) throw AppErrorException("err_folder_empty")
        val candidate = File(trimmed)
        if (!candidate.isAbsolute) throw AppErrorException("err_folder_not_absolute", trimmed)
        if (candidate.exists() && !candidate.isDirectory) {
            throw AppErrorException("err_folder_not_directory", trimmed)
        }
        val root = File(canonicalPath(candidate))
        val path = canonicalPath(root)
        val home = File(System.getProperty("user.home") ?: ".")
        val homePath = canonicalPath(home)
        val appDataPath = canonicalPath(File(home, ".rsync"))
        val parent = root.parentFile
        if (parent == null || path == homePath || overlaps(path, appDataPath)) {
            throw AppErrorException("err_folder_unsafe", root.path)
        }
        // Ancestors of home (/home, /Users, C:\Users) would swallow every
        // account on the machine; the home dir itself is rejected above.
        if (isSameOrInside(homePath, path)) {
            throw AppErrorException("err_folder_unsafe", root.path)
        }
        if (!isSameOrInside(path, homePath)) {
            if (path in EXACT_UNSAFE_ROOTS || SYSTEM_ROOTS.any { overlaps(path, it) }) {
                throw AppErrorException("err_folder_unsafe", root.path)
            }
        }
        // Overlap / nesting against every other vault's root: the one in
        // state, the persisted one, and its default (a not-yet-opened vault
        // will land on the default, so nesting under it is still a clash).
        for (other in vaults) {
            if (other.id == vaultId) continue
            val known = listOfNotNull(
                // folderPaths shows the SAF tree URI when one is bound;
                // that is not a filesystem path and must not take part
                // in overlap checks (the mirror root below still does).
                folderPaths[other.id]?.takeUnless { it.contains("://") },
                secure.get("vault_root_${other.id}"),
                File(home, "RsyncVaults/${other.id}").absolutePath
            )
            if (known.any { overlaps(path, canonicalPath(File(it))) }) {
                throw AppErrorException("err_folder_overlaps_vault", other.name)
            }
        }
        return root
    }
}
