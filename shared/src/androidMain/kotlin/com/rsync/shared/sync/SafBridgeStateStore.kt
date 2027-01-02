package com.rsync.shared.sync

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Atomic JSON persistence for [AndroidSafBridge] per-vault sync state
 * (`filesDir/saf-bridge/<vaultId>.json`), with forensic `.corrupt-*`
 * backup on parse failure.
 */
internal object SafBridgeStateStore {
    fun stateFile(context: Context, vaultId: String): File {
        val safeVaultId = SyncFileIo.sanitizeVaultId(vaultId)
        val dir = File(context.filesDir, "saf-bridge").apply { mkdirs() }
        return File(dir, "$safeVaultId.json")
    }

    fun load(
        context: Context,
        vaultId: String,
        onCorruptReset: () -> Unit
    ): MutableMap<String, BridgeStateEntry> {
        val file = stateFile(context, vaultId)
        if (!file.exists()) return mutableMapOf()
        return try {
            val root = JSONObject(file.readText())
            val entries = root.getJSONObject("entries")
            val result = mutableMapOf<String, BridgeStateEntry>()
            val keys = entries.keys()
            while (keys.hasNext()) {
                val path = keys.next()
                val obj = entries.getJSONObject(path)
                result[path] = BridgeStateEntry(
                    hash = obj.getString("hash"),
                    safSize = obj.optLong("safSize", 0),
                    safModifiedMs = obj.optLong("safModifiedMs", 0),
                    mirrorSize = obj.optLong("mirrorSize", 0),
                    mirrorModifiedMs = obj.optLong("mirrorModifiedMs", 0)
                )
            }
            result
        } catch (_: Exception) {
            // Corrupt state: keep it for forensics and start from an
            // empty baseline. Empty baseline is the safe direction —
            // the planner copies/adopts/conflicts but never deletes —
            // whereas guessing at a half-parsed baseline could delete.
            try {
                val backup = File(
                    file.parentFile,
                    file.name + ".corrupt-" + System.currentTimeMillis()
                )
                file.renameTo(backup)
            } catch (_: Exception) {
            }
            onCorruptReset()
            mutableMapOf()
        }
    }

    fun save(
        context: Context,
        vaultId: String,
        state: Map<String, BridgeStateEntry>
    ) {
        val entries = JSONObject()
        for ((path, entry) in state) {
            entries.put(
                path,
                JSONObject()
                    .put("hash", entry.hash)
                    .put("safSize", entry.safSize)
                    .put("safModifiedMs", entry.safModifiedMs)
                    .put("mirrorSize", entry.mirrorSize)
                    .put("mirrorModifiedMs", entry.mirrorModifiedMs)
            )
        }
        val root = JSONObject().put("version", 1).put("entries", entries)
        val file = stateFile(context, vaultId)
        val tmp = File(file.parentFile, file.name + ".tmp-" + UUID.randomUUID())
        try {
            val payload = root.toString().toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp).use { out ->
                out.write(payload)
                out.fd.sync()
            }
            SyncFileIo.moveIntoPlace(tmp, file) {
                FileOutputStream(file).use { out ->
                    out.write(payload)
                    out.fd.sync()
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
