package org.evensteven.phone.report

import org.json.JSONObject
import android.content.Context
import java.io.File
import java.util.UUID

/**
 * Issue #828: drafts in app-private files, at most 5, deleted after 7 days.
 */
class ReportDraftStore(private val dir: File) {

    init {
        dir.mkdirs()
    }

    private val expiryMs = 7L * 24 * 60 * 60 * 1000
    private val maxDrafts = 5

    fun save(draft: ReportDraft): ReportDraft {
        sweep()
        val id = draft.id.ifBlank { UUID.randomUUID().toString() }
        val createdAt = if (draft.createdAtMs > 0) draft.createdAtMs else System.currentTimeMillis()
        val stored = draft.copy(id = id, createdAtMs = createdAt)
        write(stored)
        enforceBound()
        return stored
    }

    fun list(): List<ReportDraft> {
        sweep()
        return dir.listFiles()
            ?.filter { it.name.startsWith("draft-") && it.name.endsWith(".json") }
            ?.mapNotNull { read(it) }
            ?.sortedByDescending { it.createdAtMs }
            ?: emptyList()
    }

    fun get(id: String): ReportDraft? = list().firstOrNull { it.id == id }

    fun delete(id: String): Boolean = File(dir, fileName(id)).delete()

    private fun enforceBound() {
        val drafts = list()
        if (drafts.size <= maxDrafts) return
        drafts.sortedBy { it.createdAtMs }
            .take(drafts.size - maxDrafts)
            .forEach { File(dir, fileName(it.id)).delete() }
    }

    private fun sweep() {
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { f ->
            read(f)?.takeIf { now - it.createdAtMs > expiryMs }?.let { f.delete() }
        }
    }

    private fun write(draft: ReportDraft) {
        val json = JSONObject()
            .put("id", draft.id)
            .put("createdAtMs", draft.createdAtMs)
            .put("description", draft.description)
            .put("steps", draft.steps)
            .put("expected", draft.expected)
        val tmp = File(dir, fileName(draft.id) + ".tmp")
        tmp.writeText(json.toString())
        tmp.renameTo(File(dir, fileName(draft.id)))
    }

    private fun read(f: File): ReportDraft? = runCatching {
        val json = JSONObject(f.readText())
        ReportDraft(
            id = json.getString("id"),
            createdAtMs = json.getLong("createdAtMs"),
            description = json.optString("description"),
            steps = json.optString("steps"),
            expected = json.optString("expected"),
        )
    }.getOrNull()

    private fun fileName(id: String) = "draft-$id.json"

    companion object {
        fun of(context: Context) = ReportDraftStore(File(context.filesDir, "report-drafts"))
    }
}
