package com.opiconchanger.utils

import android.content.Context
import com.opiconchanger.model.IconRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class TemplateEntry(val pkg: String, val iconPackPkg: String, val drawableResName: String)

data class IconTemplate(
    val id: String,
    val name: String,
    val createdAt: Long,
    val entries: List<TemplateEntry>
)

object TemplateStore {
    private const val FILE_NAME = "templates.json"
    private const val VERSION = 1

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    internal fun isValidTemplateName(name: String): Boolean = name.trim().isNotEmpty()

    internal fun isValidTemplateEntry(entry: TemplateEntry): Boolean =
        IconRequest.isValidPackageName(entry.pkg) &&
            IconRequest.isValidPackageName(entry.iconPackPkg) &&
            IconRequest.isValidResourceName(entry.drawableResName)

    private fun writeAll(context: Context, items: List<IconTemplate>) {
        val target = file(context)
        val tmp = File(target.parentFile, "$FILE_NAME.tmp")
        tmp.writeText(encode(items))
        if (!tmp.renameTo(target)) {
            target.writeText(encode(items))
            tmp.delete()
        }
    }

    fun list(context: Context): List<IconTemplate> =
        runCatching { decode(file(context).readText()) }.getOrDefault(emptyList())

    fun create(context: Context, name: String, entries: List<TemplateEntry>): IconTemplate {
        if (!isValidTemplateName(name)) throw IllegalArgumentException("template name must not be blank")
        if (entries.size > IconRequest.MAX_ITEMS)
            throw IllegalArgumentException("template entries exceed ${IconRequest.MAX_ITEMS}")
        if (entries.any { !isValidTemplateEntry(it) })
            throw IllegalArgumentException("template entries contain invalid icon references")
        val template = IconTemplate(
            id = UUID.randomUUID().toString(),
            name = name.trim(),
            createdAt = System.currentTimeMillis(),
            entries = entries
        )
        writeAll(context, list(context) + template)
        return template
    }

    fun rename(context: Context, id: String, newName: String): Boolean {
        if (!isValidTemplateName(newName)) return false
        val all = list(context).toMutableList()
        val idx = all.indexOfFirst { it.id == id }
        if (idx < 0) return false
        all[idx] = all[idx].copy(name = newName.trim())
        writeAll(context, all)
        return true
    }

    fun delete(context: Context, id: String): Boolean {
        val all = list(context)
        val remaining = all.filterNot { it.id == id }
        if (remaining.size == all.size) return false
        writeAll(context, remaining)
        return true
    }

    internal fun encode(items: List<IconTemplate>): String {
        val templates = JSONArray()
        for (t in items) {
            val entries = JSONArray()
            for (e in t.entries) {
                entries.put(
                    JSONObject()
                        .put("pkg", e.pkg)
                        .put("iconPackPkg", e.iconPackPkg)
                        .put("drawableResName", e.drawableResName)
                )
            }
            templates.put(
                JSONObject()
                    .put("id", t.id)
                    .put("name", t.name)
                    .put("createdAt", t.createdAt)
                    .put("entries", entries)
            )
        }
        return JSONObject().put("version", VERSION).put("templates", templates).toString()
    }

    internal fun decode(json: String): List<IconTemplate> = try {
        val templates = JSONObject(json).optJSONArray("templates") ?: JSONArray()
        (0 until templates.length()).mapNotNull { i ->
            val o = templates.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id", "")
            val name = o.optString("name", "")
            if (id.isBlank() || name.isBlank()) return@mapNotNull null
            val arr = o.optJSONArray("entries") ?: JSONArray()
            val entries = (0 until arr.length()).mapNotNull { j ->
                val e = arr.optJSONObject(j) ?: return@mapNotNull null
                TemplateEntry(
                    e.optString("pkg", ""),
                    e.optString("iconPackPkg", ""),
                    e.optString("drawableResName", "")
                ).takeIf(::isValidTemplateEntry)
            }
            IconTemplate(id, name, o.optLong("createdAt", 0L), entries)
        }
    } catch (_: Exception) {
        emptyList()
    }
}
