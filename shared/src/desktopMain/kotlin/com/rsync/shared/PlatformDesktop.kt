package com.rsync.shared

import com.sun.jna.platform.win32.Crypt32Util
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.text.Normalizer

actual fun normalizeNfc(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFC)

actual fun normalizeNfd(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFD)

actual fun platformName(): String {
    val os = System.getProperty("os.name")?.lowercase() ?: return "desktop"
    return when {
        "win" in os -> "windows"
        "mac" in os || "darwin" in os -> "macos"
        "linux" in os -> "linux"
        else -> "desktop"
    }
}

actual fun nowMillis(): Long = System.currentTimeMillis()

actual fun createHttpClient(): HttpClient = HttpClient(CIO) {
    followRedirects = false
    install(ContentNegotiation) {
        json(apiJson)
    }
    install(WebSockets)
    install(HttpTimeout) {
        connectTimeoutMillis = HTTP_CONNECT_TIMEOUT_MS
        socketTimeoutMillis = HTTP_SOCKET_TIMEOUT_MS
        requestTimeoutMillis = HTTP_REQUEST_TIMEOUT_MS
    }
}

actual fun createSecureStore(): SecureStore = DesktopDpapiSecureStore()

/**
 * Windows DPAPI backed key/value store persisted under ~/.rsync/secure.dat.
 *
 * Fail-closed contract (P0): secrets are never persisted in plaintext.
 * - On Windows, if DPAPI encryption fails, [save] throws and writes nothing;
 *   any pre-existing store file is left untouched.
 * - On non-Windows platforms there is no OS keystore integration yet
 *   (macOS Keychain / Linux libsecret are future work), so persisting is
 *   refused with an exception instead of silently writing plaintext.
 *   Reading a non-existent store still returns null, and removing an absent
 *   key is a no-op, so a fresh non-Windows install can start; it just cannot
 *   save credentials (e.g. stay logged in) until a keystore backend exists.
 * - If the store file exists but cannot be decrypted or parsed, [load]
 *   throws and leaves the file exactly as-is. It is deliberately NOT treated
 *   as an empty store: silently continuing would let the next save overwrite
 *   (destroy) credentials that might still be recoverable by hand. The
 *   trade-off is that a corrupt store blocks login until the user restores a
 *   backup or manually deletes the file to reset it.
 * - Legacy plaintext files written by older builds (base64url key=value
 *   lines, produced when DPAPI was unavailable or failed) are recognised by
 *   strict parsing. On Windows they are migrated immediately: re-encrypted
 *   with DPAPI and atomically replaced before the values are used, so
 *   plaintext does not linger. If migration encryption fails, the operation
 *   throws and the plaintext file is left untouched (no data loss). On
 *   non-Windows, a legacy plaintext file is refused with an error and left
 *   untouched for manual migration on Windows.
 *
 * The [SecureStore] interface is unchanged; failures surface as
 * [IllegalStateException] with a message that never contains secret values.
 * load/save are only called while holding [mutex], so the in-process
 * read-modify-write cycle is serialised. Cross-process races are not locked,
 * but writes are atomic (see [writeAtomically]), so the file is never torn.
 */
class DesktopDpapiSecureStore : SecureStore {
    private val mutex = Mutex()
    private val file: File = File(
        System.getProperty("user.home") ?: ".",
        ".rsync/secure.dat"
    )
    private val isWindows: Boolean =
        System.getProperty("os.name")?.contains("win", ignoreCase = true) == true

    private fun load(): MutableMap<String, String> {
        if (!file.exists()) return mutableMapOf()
        val raw = try {
            file.readBytes()
        } catch (e: IOException) {
            throw IllegalStateException(
                "Secure store exists but cannot be read: ${file.absolutePath}. " +
                    "Refusing to treat it as empty; the file was left untouched.",
                e
            )
        }
        if (raw.isEmpty()) {
            // A zero-byte file is the legacy encoding of an empty store (the
            // old plaintext fallback wrote "" for an empty map). It contains
            // no secrets, so treating it as empty loses nothing; the next
            // successful Windows save rewrites it DPAPI-encrypted.
            return mutableMapOf()
        }

        var dpapiError: Throwable? = null
        if (isWindows) {
            val plain = try {
                Crypt32Util.cryptUnprotectData(raw)
            } catch (e: Throwable) {
                dpapiError = e
                null
            }
            if (plain != null) {
                val parsed = try {
                    parse(plain)
                } finally {
                    plain.fill(0)
                }
                return parsed ?: throw IllegalStateException(
                    "Secure store decrypted but its contents are corrupted: " +
                        "${file.absolutePath}. Refusing to treat it as empty or " +
                        "overwrite it; restore a backup or delete the file " +
                        "manually to reset stored credentials."
                )
            }
            // DPAPI failed: this may be a legacy plaintext file (see below),
            // or a corrupted / foreign-user DPAPI blob.
        }

        val legacy = parse(raw)
        if (legacy != null) {
            if (!isWindows) {
                throw IllegalStateException(
                    "Found a legacy plaintext secure store at ${file.absolutePath}, " +
                        "but this platform has no OS keystore integration " +
                        "(DPAPI is Windows-only; macOS Keychain / Linux libsecret " +
                        "are not implemented yet). Refusing to use or rewrite it " +
                        "in plaintext; the file was left untouched. Migrate it " +
                        "by running the Windows build once, or delete it manually " +
                        "to reset stored credentials."
                )
            }
            // Windows migration: encrypt and atomically replace before use.
            // save() encrypts before touching the file, so if DPAPI fails it
            // throws and the plaintext original remains intact.
            save(legacy)
            return legacy
        }

        throw IllegalStateException(
            if (isWindows) {
                "Secure store cannot be decrypted (corrupted, or encrypted for " +
                    "a different Windows user) and is not a recognised legacy " +
                    "format: ${file.absolutePath}. Refusing to treat it as " +
                    "empty or overwrite it; restore a backup or delete the " +
                    "file manually to reset stored credentials."
            } else {
                "Secure store exists but cannot be decrypted on this platform " +
                    "(DPAPI is Windows-only; macOS Keychain / Linux libsecret " +
                    "are not implemented yet) or is corrupted: " +
                    "${file.absolutePath}. Refusing to treat it as empty or " +
                    "overwrite it; the file was left untouched."
            },
            dpapiError
        )
    }

    /**
     * Strictly parses the base64url "key=value" line format. Returns null for
     * anything that is not exactly that format (invalid UTF-8, missing or
     * extra '=', non-canonical base64url, duplicate keys), which is what
     * distinguishes a legacy plaintext file from a DPAPI blob or corruption.
     */
    private fun parse(bytes: ByteArray): MutableMap<String, String>? {
        val text = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        if (text.isEmpty()) return mutableMapOf()
        val map = mutableMapOf<String, String>()
        for (line in text.split('\n')) {
            val idx = line.indexOf('=')
            if (idx <= 0 || idx != line.lastIndexOf('=')) return null
            val encodedKey = line.substring(0, idx)
            val encodedValue = line.substring(idx + 1)
            val key: String
            val value: String
            try {
                key = Base64UrlCodec.decode(encodedKey)
                value = Base64UrlCodec.decode(encodedValue)
            } catch (_: Throwable) {
                return null
            }
            // Canonical-form check: rejects lossy decodes and any characters
            // the decoder might have silently ignored.
            if (Base64UrlCodec.encode(key) != encodedKey ||
                Base64UrlCodec.encode(value) != encodedValue
            ) {
                return null
            }
            if (map.containsKey(key)) return null
            map[key] = value
        }
        return map
    }

    private fun save(map: Map<String, String>) {
        if (!isWindows) {
            throw IllegalStateException(
                "Refusing to persist secrets on this platform: no OS keystore " +
                    "integration is available (DPAPI is Windows-only; macOS " +
                    "Keychain / Linux libsecret are not implemented yet). " +
                    "Nothing was written; credentials cannot be saved here."
            )
        }
        val text = map.entries.joinToString("\n") {
            Base64UrlCodec.encode(it.key) + "=" + Base64UrlCodec.encode(it.value)
        }
        val plain = text.encodeToByteArray()
        val bytes = try {
            Crypt32Util.cryptProtectData(plain)
        } catch (e: Throwable) {
            throw IllegalStateException(
                "DPAPI encryption failed; refusing to write secrets in " +
                    "plaintext. Any existing secure store was left untouched.",
                e
            )
        } finally {
            plain.fill(0)
        }
        if (bytes.isEmpty()) {
            throw IllegalStateException(
                "DPAPI encryption returned no data; refusing to write secrets " +
                    "in plaintext. Any existing secure store was left untouched."
            )
        }
        writeAtomically(bytes)
    }

    /**
     * Writes via a temp file in the same directory: fsync the temp file,
     * then ATOMIC_MOVE over the target (falling back to REPLACE_EXISTING
     * where atomic move is unsupported), then best-effort fsync of the
     * directory so the rename itself is durable. The temp file only ever
     * contains DPAPI ciphertext. On failure the previous store stays in
     * place and the temp file is removed.
     */
    private fun writeAtomically(bytes: ByteArray) {
        val dir = file.absoluteFile.parentFile
            ?: throw IllegalStateException(
                "Secure store path has no parent directory: ${file.absolutePath}"
            )
        try {
            Files.createDirectories(dir.toPath())
        } catch (e: IOException) {
            throw IllegalStateException(
                "Cannot create secure store directory: ${dir.absolutePath}",
                e
            )
        }
        restrictPosixPermissions(dir, "rwx------")

        var temp: File? = null
        try {
            temp = Files.createTempFile(dir.toPath(), "secure", ".tmp").toFile()
            // Restrict before writing so the file is never briefly
            // world-readable; the move preserves these permissions.
            restrictPosixPermissions(temp, "rw-------")
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                out.channel.force(true)
            }
            try {
                Files.move(
                    temp.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    temp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            temp = null // Successfully moved into place.
            restrictPosixPermissions(file, "rw-------")
            fsyncDirectoryBestEffort(dir)
        } catch (e: IOException) {
            throw IllegalStateException(
                "Failed to write secure store: ${file.absolutePath}. " +
                    "Any previous store was left in place.",
                e
            )
        } finally {
            temp?.let {
                try {
                    Files.deleteIfExists(it.toPath())
                } catch (_: IOException) {
                    // Best effort: a leftover temp file holds only ciphertext.
                }
            }
        }
    }

    /**
     * Best-effort POSIX permission tightening (0600 file / 0700 directory).
     * Skipped on Windows, where DPAPI is the protection and ACLs are
     * inherited. Currently unreachable on POSIX platforms because persisting
     * there is refused outright; kept so a future Keychain/libsecret backend
     * (or any platform-check change) inherits safe permissions by default.
     * Filesystems without POSIX permissions are ignored rather than failing
     * the save.
     */
    private fun restrictPosixPermissions(target: File, permissions: String) {
        if (isWindows) return
        try {
            Files.setPosixFilePermissions(
                target.toPath(),
                PosixFilePermissions.fromString(permissions)
            )
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem: nothing to tighten.
        } catch (_: IOException) {
            // Best effort only; see KDoc above.
        }
    }

    private fun fsyncDirectoryBestEffort(dir: File) {
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
        } catch (_: Throwable) {
            // Best effort: some platforms (notably Windows) cannot fsync a
            // directory this way; the file itself was already fsynced.
        }
    }

    override suspend fun put(key: String, value: String) = mutex.withLock {
        val map = load()
        map[key] = value
        save(map)
    }

    override suspend fun get(key: String): String? = mutex.withLock {
        load()[key]
    }

    override suspend fun remove(key: String) = mutex.withLock {
        val map = load()
        // Removing an absent key persists nothing, so it stays a no-op even
        // on platforms where saving is refused (e.g. logout cleanup).
        if (map.remove(key) != null) {
            save(map)
        }
    }
}

internal object Base64UrlCodec {
    fun encode(value: String): String = com.rsync.shared.crypto.Base64Url.encode(value.encodeToByteArray())
    fun decode(value: String): String = com.rsync.shared.crypto.Base64Url.decode(value).decodeToString()
}
