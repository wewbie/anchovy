package com.anchovy.agent

import android.content.ContentValues
import android.content.Context
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.IOException

/**
 * The agent's files, in the shared storage under Download/Anchovy, where the Files app and other apps see
 * them. They go through the MediaStore, so no storage permission is needed; that also means the agent can
 * only read and overwrite files it created itself, and nothing outside Download/Anchovy can be reached
 * through a path.
 */
object FileStore {

    private const val BASE = "Download/Anchovy"

    private val MIME_TYPES = mapOf(
        "txt" to "text/plain", "md" to "text/markdown", "log" to "text/plain", "csv" to "text/csv",
        "json" to "application/json", "xml" to "application/xml", "html" to "text/html", "htm" to "text/html",
        "yaml" to "text/yaml", "yml" to "text/yaml", "ics" to "text/calendar",
    )

    /** One row of the MediaStore below [BASE]. [path] is relative to the storage root, e.g. "Download/Anchovy/notes/a.txt". */
    private class Row(val id: Long, val path: String, val folder: Boolean, val size: Long)

    /** Where the agent's folder is, as the Files app shows it. */
    fun location(context: Context): String = BASE

    private fun canonical(relativePath: String): String? = AgentLogic.safePath(relativePath)?.let { "$BASE/$it" }

    /** Everything below Download/Anchovy that this app may see, with paths cleaned up for comparing. */
    private fun rows(context: Context): List<Row> {
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE)
        val result = ArrayList<Row>()
        val cursor = try {
            context.contentResolver.query(
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf("$BASE%"),
                null,
            )
        } catch (e: Exception) {
            null
        } ?: return result
        cursor.use {
            val idColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val pathColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val nameColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            while (it.moveToNext()) {
                val name = it.getString(nameColumn) ?: continue
                val dir = (it.getString(pathColumn) ?: "").trimEnd('/')
                val path = if (dir.isEmpty()) name else "$dir/$name"
                val prefix = "$BASE/"
                // "Download/AnchovyOld/x" starts with the same letters but is not ours.
                if (path != BASE && !path.startsWith(prefix)) continue
                val folder = it.getString(mimeColumn) == DocumentsContract.Document.MIME_TYPE_DIR
                result.add(Row(it.getLong(idColumn), path, folder, it.getLong(sizeColumn)))
            }
        }
        return result
    }

    private fun mimeType(name: String): String =
        MIME_TYPES[name.substringAfterLast('.', "").lowercase()] ?: "text/plain"

    /**
     * Writes UTF-8 text to [relativePath] under Download/Anchovy, making folders on the way. Returns the
     * outcome line for the transcript.
     */
    fun write(context: Context, relativePath: String, content: String): String {
        val t = Language.from(SettingsStore.load(context).language).strings
        val safe = AgentLogic.safePath(relativePath)
            ?: return t.fsNotFileName(relativePath, BASE)
        val target = "$BASE/$safe"
        val name = target.substringAfterLast('/')
        val folder = target.substringBeforeLast('/', "")
        val all = rows(context)
        val existing = all.firstOrNull { it.path == target }
        if (existing != null && existing.folder) return t.fsIsFolder(safe)
        val resolver = context.contentResolver
        val uri = if (existing != null) {
            android.content.ContentUris.withAppendedId(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), existing.id)
        } else {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType(name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, if (folder == BASE) BASE else "$folder/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val inserted = try {
                resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            } catch (e: Exception) {
                null
            } ?: return t.fsNotCreated(safe, BASE)
            try {
                writeBody(resolver, inserted, content, t)
                resolver.update(inserted, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                inserted
            } catch (e: Exception) {
                resolver.delete(inserted, null, null)
                return t.fsNotWritten(safe, e.message.orEmpty())
            }
        }
        if (existing != null) {
            try {
                writeBody(resolver, uri, content, t)
            } catch (e: Exception) {
                return t.fsNotWritten(safe, e.message.orEmpty())
            }
        }
        // With a name that was taken by someone else's file, the storage picks a free name; report the real one.
        val written = rows(context).firstOrNull { it.id == android.content.ContentUris.parseId(uri) }
        val finalPath = written?.path?.removePrefix("$BASE/") ?: safe
        val what = if (existing != null) t.fsOverwrote else t.fsCreated
        return t.fsFileWritten(what, finalPath, BASE, size(written?.size ?: content.toByteArray(Charsets.UTF_8).size.toLong(), t))
    }

    private fun writeBody(resolver: android.content.ContentResolver, uri: android.net.Uri, content: String, t: Strings) {
        val stream = resolver.openOutputStream(uri, "w") ?: throw IOException(t.fsStorageClosed)
        stream.use { it.write(content.toByteArray(Charsets.UTF_8)) }
    }

    /**
     * The text of [relativePath], cut to [limit] characters. For a folder, its direct contents instead.
     * Returns the outcome line for the transcript.
     */
    fun read(context: Context, relativePath: String, limit: Int = 12_000): String {
        val t = Language.from(SettingsStore.load(context).language).strings
        val safe = AgentLogic.safePath(relativePath) ?: return t.fsNotPath(relativePath, BASE)
        val target = "$BASE/$safe"
        val all = rows(context)
        val file = all.firstOrNull { it.path == target }
        if (file != null && !file.folder) {
            return try {
                val bytes = context.contentResolver.openInputStream(
                    android.content.ContentUris.withAppendedId(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), file.id)
                )?.use { it.readBytes() } ?: throw IOException(t.fsStorageClosed)
                val text = String(bytes, Charsets.UTF_8)
                val cut = if (text.length > limit) text.take(limit) else text
                val more = if (text.length > limit) t.fsMoreCharacters(text.length - limit) else ""
                t.fsFileContains(safe, BASE, "$cut$more")
            } catch (e: Exception) {
                t.fsNotRead(safe, e.message.orEmpty())
            }
        }
        val inside = all.filter { it.path.startsWith("$target/") }
        if (file?.folder == true || inside.isNotEmpty()) {
            val names = inside
                .map { it.path.removePrefix("$target/") }
                .filter { it.isNotEmpty() }
                .map { if (it.contains('/')) it.substringBefore('/') + "/" else it }
                .distinct()
                .sorted()
            return if (names.isEmpty()) t.fsEmptyFolder(safe) else t.fsFolder(safe, BASE, names.joinToString(", "))
        }
        return t.fsNothingThere(safe, BASE)
    }

    private fun size(bytes: Long, t: Strings): String =
        if (bytes < 1024) t.fsBytes(bytes.toInt()) else String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
}
