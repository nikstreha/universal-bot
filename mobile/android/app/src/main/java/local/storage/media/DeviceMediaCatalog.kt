package local.storage.media

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.content.ContentResolver
import android.provider.MediaStore
import android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
import android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
import org.json.JSONArray
import org.json.JSONObject

/** Local indexed photos/videos only. Never accepts filesystem paths from JS. */
class DeviceMediaCatalog(private val context: Context) {
    private val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
    private val projection = arrayOf("_id", "_display_name", "_size", "mime_type", "media_type", "volume_name", "date_added")

    private fun visible(kind: String): String {
        val filter = when (kind) {
            "all" -> "media_type IN ($MEDIA_TYPE_IMAGE,$MEDIA_TYPE_VIDEO)"
            "photo" -> "media_type=$MEDIA_TYPE_IMAGE"
            "video" -> "media_type=$MEDIA_TYPE_VIDEO"
            else -> throw IllegalArgumentException("Неизвестный тип медиа")
        }
        return "$filter AND is_pending=0 AND is_trashed=0"
    }

    private fun file(cursor: Cursor): JSONObject {
        val volume = cursor.getString(5)
        val video = cursor.getInt(4) == MEDIA_TYPE_VIDEO
        val base = if (video) MediaStore.Video.Media.getContentUri(volume) else MediaStore.Images.Media.getContentUri(volume)
        return JSONObject().put("uri", ContentUris.withAppendedId(base, cursor.getLong(0)).toString())
            .put("name", cursor.getString(1) ?: "file").put("size", cursor.getLong(2).coerceAtLeast(0))
            .put("mime", cursor.getString(3) ?: if (video) "video/mp4" else "image/jpeg")
            .put("kind", if (video) "video" else "photo")
    }

    fun albums(kind: String): JSONArray {
        val albums = linkedMapOf<String, JSONObject>()
        context.contentResolver.query(collection, arrayOf("volume_name", "bucket_id", "bucket_display_name"), visible(kind), null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) + ":" + cursor.getString(1)
                val album = albums.getOrPut(id) {
                    JSONObject().put("id", id).put("name", cursor.getString(2) ?: "Без альбома").put("count", 0)
                }
                album.put("count", album.getInt("count") + 1)
            }
        }
        return JSONArray(albums.values.sortedBy { it.getString("name").lowercase() })
    }

    fun page(album: String, pageCursor: String, order: String, kind: String): JSONObject {
        require(order in setOf("asc", "desc"))
        val ascending = order == "asc"
        val direction = if (ascending) "ASC" else "DESC"
        val comparison = if (ascending) ">" else "<"
        val clauses = mutableListOf(visible(kind))
        val arguments = mutableListOf<String>()
        if (album.isNotEmpty()) {
            val parts = album.split(':', limit = 2)
            require(parts.size == 2 && parts.all { it.isNotEmpty() })
            clauses.add("volume_name=? AND bucket_id=?")
            arguments.addAll(parts)
        }
        if (pageCursor.isNotEmpty()) {
            val anchor = JSONArray(pageCursor)
            val id = anchor.getLong(1).also { require(it > 0) }.toString()
            val volume = anchor.getString(2)
            val sameDate = "(_id$comparison? OR (_id=? AND volume_name$comparison?))"
            if (anchor.isNull(0)) {
                val laterDates = if (ascending) "date_added IS NOT NULL OR " else ""
                clauses.add("(${laterDates}(date_added IS NULL AND $sameDate))")
            } else {
                val date = anchor.getLong(0).toString()
                val undated = if (ascending) "" else "date_added IS NULL OR "
                clauses.add("(${undated}date_added$comparison? OR (date_added=? AND $sameDate))")
                arguments.addAll(listOf(date, date))
            }
            arguments.addAll(listOf(id, id, volume))
        }
        val query = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, clauses.joinToString(" AND "))
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arguments.toTypedArray())
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "date_added $direction, _id $direction, volume_name $direction")
            putInt(ContentResolver.QUERY_ARG_LIMIT, 121)
        }
        val items = JSONArray()
        var nextCursor: String? = null
        var more = false
        context.contentResolver.query(collection, projection, query, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (items.length() == 120) { more = true; break }
                items.put(file(cursor))
                val date = if (cursor.isNull(6)) JSONObject.NULL else cursor.getLong(6)
                nextCursor = JSONArray().put(date).put(cursor.getLong(0)).put(cursor.getString(5)).toString()
            }
        }
        return JSONObject().put("items", items).put("next_cursor", if (more) nextCursor else JSONObject.NULL)
    }

    fun resolve(raw: String): JSONObject {
        val uri = Uri.parse(raw)
        val parts = uri.pathSegments
        require(uri.scheme == "content" && uri.authority == "media" && uri.query == null && uri.fragment == null)
        require(parts.size == 4 && parts[1] in setOf("images", "video") && parts[2] == "media")
        val id = parts[3].toLong(); require(id > 0)
        val kind = if (parts[1] == "images") "photo" else "video"
        return context.contentResolver.query(collection, projection, "${visible(kind)} AND _id=? AND volume_name=?",
            arrayOf(id.toString(), parts[0]), null)?.use { cursor ->
            require(cursor.moveToFirst()) { "Файл больше недоступен. Обновите выбор." }
            file(cursor).also { require(it.getString("uri") == raw) }
        } ?: throw IllegalArgumentException("Не удалось прочитать файл")
    }
}
