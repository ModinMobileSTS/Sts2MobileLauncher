package com.godot.game.steam.download

import android.content.Context
import com.godot.game.steam.download.Sts2SteamPayloadDownloader.Selection
import java.io.Closeable
import java.io.File
import org.json.JSONException
import org.json.JSONObject

/** A small UI index, never proof that a chunk exists. The Steam manifest and staging files decide that. */
internal class SteamPayloadCheckpoint(
    context: Context,
    private val directory: File,
    private val selection: Selection,
    private val snapshotId: String,
    private val totalBytes: Long,
) : Closeable {
    private val prefs = preferences(context)
    private var written = 0L
    private var saved = 0L

    fun record(bytes: Long) {
        written = bytes
        if (bytes <= 0L || bytes == saved) return
        if (saved == 0L || bytes - saved >= SAVE_INTERVAL || bytes == totalBytes) {
            save()
        }
    }

    private fun save() {
        val value = JSONObject()
            .put("request_branch", selection.requestBranch)
            .put("mode", when {
                !selection.isManifest -> "branch"
                selection.sourceBranch.isEmpty() -> "manual"
                else -> "current"
            })
            .put("manifest_id", snapshotId)
            .put("written", written)
            .put("total", totalBytes)
        val edit = prefs.edit().putString(directory.name, value.toString())
        // Make the first resume entry durable before more data is fetched. Later counts are hints.
        if (saved == 0L) edit.commit() else edit.apply()
        saved = written
    }

    override fun close() {
        if (!directory.isDirectory) {
            // Installation atomically moved the directory. Never move resume metadata into the game.
            prefs.edit().remove(directory.name).apply()
        } else if (written > 0L && written != saved) {
            save()
        }
    }

    companion object {
        private const val SAVE_INTERVAL = 16L * 1024 * 1024
        private val TASK_NAME = Regex("payload-[0-9a-f]{24}")

        private fun preferences(context: Context) =
            context.getSharedPreferences("sts2_steam_payload_downloads", Context.MODE_PRIVATE)

        fun forget(context: Context, directory: File) {
            preferences(context).edit().remove(directory.name).apply()
        }

        fun pending(context: Context, root: File): List<Selection> = preferences(context).all.mapNotNull { (task, text) ->
            if (text !is String || !TASK_NAME.matches(task) || !File(root, task).isDirectory) return@mapNotNull null
            try {
                val json = JSONObject(text)
                val written = json.getLong("written")
                val total = json.getLong("total")
                if (written !in 1L..total) return@mapNotNull null
                Selection.restore(task, json.getString("request_branch"), json.getString("mode"),
                    json.getString("manifest_id"), written, total)
            } catch (_: JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }.sortedBy { it.requestBranch }
    }
}
