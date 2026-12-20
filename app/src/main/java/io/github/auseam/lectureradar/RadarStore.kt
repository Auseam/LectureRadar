package io.github.auseam.lectureradar

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.ConnectivityManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class RadarConnection(val address: String, val token: String, val storageKey: String) {
    val credentialKey = radarDigest("$address\u0000$token")
}

internal class PreparedRadarConnection(val value: RadarConnection, val previousGeneration: String?)

internal fun JSONObject.radarStringOrNull(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key).takeIf(String::isNotBlank)

internal fun ByteArray.radarHex(): String {
    val digits = "0123456789abcdef"
    return buildString(size * 2) {
        this@radarHex.forEach { byte ->
            val value = byte.toInt() and 255
            append(digits[value shr 4])
            append(digits[value and 15])
        }
    }
}

internal fun radarDigest(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).radarHex()

class RadarStore internal constructor(context: Context, private val keyFactory: () -> SecretKey) {
    constructor(context: Context) : this(context, Companion::deviceKey)

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("lecture_radar_connection", Context.MODE_PRIVATE)
    private val database = StoreDb(app)
    private val fileRoot = File(app.filesDir, "radar-files")

    companion object {
        private const val KEY_ALIAS = "io.github.auseam.lectureradar.connection.v1"
        private const val DEFAULT_CACHE_BYTES = 128L * 1024 * 1024
        private val SHANGHAI = ZoneId.of("Asia/Shanghai")
        private val credentialLock = Any()
        private val fileLock = Any()
        internal val syncLock = Any()

        private fun deviceKey(): SecretKey {
            val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keys.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
                generateKey()
            }
        }
    }

    fun connectionAddress(): String = prefs.getString("address", "").orEmpty()

    fun connectionConfigured(): Boolean =
        connectionAddress().isNotEmpty() && prefs.contains("sealedToken") && prefs.contains("tokenIv")

    internal fun prepareConnection(baseUrl: String, token: String?): PreparedRadarConnection = synchronized(credentialLock) {
        val address = normalizedAddress(baseUrl)
        val normalizedToken = token?.trim().orEmpty()
        val generation = prefs.getString("connectionGeneration", null)
        if (normalizedToken.isEmpty()) {
            require(address == connectionAddress() && connectionConfigured()) { "请输入该工作站的访问令牌" }
            return@synchronized PreparedRadarConnection(connection(), generation)
        }
        require(normalizedToken.length <= 512 && normalizedToken.none(Char::isWhitespace)) { "访问令牌格式无效" }
        val proposedKey = radarDigest("$address\u0000$normalizedToken")
        val same = if (address == connectionAddress() && connectionConfigured()) {
            runCatching { connection() }.getOrNull()?.takeIf { it.credentialKey == proposedKey }
        } else null
        PreparedRadarConnection(same ?: RadarConnection(address, normalizedToken, proposedKey), generation)
    }

    internal fun activateConnection(prepared: PreparedRadarConnection) = synchronized(credentialLock) {
        if (prefs.getString("connectionGeneration", null) != prepared.previousGeneration) {
            throw IOException("连接设置已变化，请重新验证")
        }
        val proposed = prepared.value
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyFactory())
        cipher.updateAAD(proposed.address.toByteArray(Charsets.UTF_8))
        val protected = cipher.doFinal(proposed.token.toByteArray(Charsets.UTF_8))
        if (!prefs.edit().putString("address", proposed.address)
                .putString("connectionStorageKey", proposed.storageKey)
                .putString("connectionGeneration", java.util.UUID.randomUUID().toString())
                .putString("sealedToken", Base64.encodeToString(protected, Base64.NO_WRAP))
                .putString("tokenIv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP)).commit()) {
            throw IOException("无法保存工作站连接")
        }
    }

    internal fun connection(): RadarConnection = synchronized(credentialLock) {
        val address = connectionAddress()
        val secured = prefs.getString("sealedToken", null)
        val iv = prefs.getString("tokenIv", null)
        if (address.isEmpty() || secured == null || iv == null) throw IOException("请先设置工作站连接")
        val token = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyFactory(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            cipher.updateAAD(address.toByteArray(Charsets.UTF_8))
            cipher.doFinal(Base64.decode(secured, Base64.NO_WRAP)).toString(Charsets.UTF_8)
        } catch (_: Exception) {
            throw IOException("本机访问令牌不可用，请重新配置连接")
        }
        RadarConnection(address, token, prefs.getString("connectionStorageKey", null) ?: radarDigest(address))
    }

    private fun normalizedAddress(value: String): String {
        val uri = try {
            URI(value.trim())
        } catch (_: Exception) {
            throw IllegalArgumentException("请输入有效的工作站 HTTPS 地址")
        }
        require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() && uri.userInfo == null &&
            uri.query == null && uri.fragment == null && (uri.port == -1 || uri.port in 1..65535) &&
            !uri.rawPath.orEmpty().contains('%') && uri.path == uri.normalize().path) {
            "请输入受信任的工作站 HTTPS 地址"
        }
        return URI("https", null, uri.host.lowercase(Locale.ROOT), uri.port, uri.path.trimEnd('/'), null, null)
            .toASCIIString()
    }

    fun cached(key: String): JSONObject? = activeKey()?.let { cached(it, key) }

    internal fun cached(server: String, key: String): JSONObject? =
        database.readableDatabase.rawQuery(
            "SELECT payload FROM pages WHERE server=? AND cache_key=?", arrayOf(server, key)
        ).use { if (it.moveToFirst()) JSONObject(it.getString(0)) else null }

    internal fun putPage(server: String, key: String, value: JSONObject) = putPages(server, mapOf(key to value))

    internal fun putPages(server: String, pages: Map<String,JSONObject>) {
        transaction { db ->
            for ((key, value) in pages) {
                val row = ContentValues().apply {
                    put("server", server)
                    put("cache_key", key)
                    put("payload", value.toString())
                    put("touched_at", System.currentTimeMillis())
                }
                check(db.insertWithOnConflict("pages", null, row, SQLiteDatabase.CONFLICT_REPLACE) >= 0)
            }
            db.execSQL(
                """DELETE FROM pages WHERE server=? AND cache_key IN (
                    SELECT cache_key FROM pages WHERE server=?
                    ORDER BY touched_at DESC, cache_key LIMIT -1 OFFSET 256)""",
                arrayOf(server, server)
            )
        }
    }

    internal fun syncCursor(server: String): String? = metadata(server, "sync_cursor")

    internal fun beginSync(server: String) {
        database.writableDatabase.delete("staged_lectures", "server=?", arrayOf(server))
    }

    internal fun stagePage(server: String, values: JSONArray) {
        transaction { db ->
            for (i in 0 until values.length()) {
                val item = values.getJSONObject(i)
                val row = item.getJSONObject("lecture")
                if (item.optString("kind") != "lecture" || row.optString("verification") != "verified") {
                    throw IOException("同步资料的核验状态无效")
                }
                putLecture(db, "staged_lectures", server, row)
            }
        }
    }

    internal fun finishSync(server: String, previousCursor: String?, newCursor: String, full: Boolean, status: JSONObject) {
        transaction { db ->
            val existing = metadata(server, "sync_cursor", db)
            if (existing != previousCursor) throw IOException("同步状态已更新，请重试")
            if (full) {
                if (status.optJSONObject("refresh")?.radarStringOrNull("valid_snapshot_at") == null) {
                    throw IOException("工作站尚无有效快照，已保留本地讲座")
                }
                db.delete("lectures", "server=?", arrayOf(server))
            } else {
                db.execSQL(
                    """
                    DELETE FROM staged_lectures WHERE server=? AND EXISTS (
                    SELECT 1 FROM lectures WHERE lectures.server=staged_lectures.server
                    AND lectures.lecture_id=staged_lectures.lecture_id
                    AND lectures.revision>staged_lectures.revision)
                    """.trimIndent(),
                    arrayOf(server)
                )
            }
            db.execSQL(
                """
                INSERT OR REPLACE INTO lectures(server,lecture_id,revision,activity_date,start_time,search_text,payload)
                SELECT server,lecture_id,revision,activity_date,start_time,search_text,payload
                FROM staged_lectures WHERE server=?
                """.trimIndent(), arrayOf(server)
            )
            writeMetadata(db, server, "sync_cursor", newCursor)
            writeMetadata(db, server, "sync_status", status.toString())
            db.delete("staged_lectures", "server=?", arrayOf(server))
        }
    }

    internal fun abandonSync(server: String) {
        database.writableDatabase.delete("staged_lectures", "server=?", arrayOf(server))
    }

    private fun putLecture(db: SQLiteDatabase, table: String, server: String, row: JSONObject) {
        val id = row.radarStringOrNull("lecture_id") ?: throw IOException("讲座标识缺失")
        val revision = row.optInt("revision", 0)
        val date = row.radarStringOrNull("activity_date")
        if (revision < 1 || date == null || runCatching { LocalDate.parse(date) }.isFailure) {
            throw IOException("讲座修订或日期无效")
        }
        val existing = db.rawQuery("SELECT revision FROM $table WHERE server=? AND lecture_id=?",
            arrayOf(server, id)).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        if (existing > revision) return
        val search = listOf("title", "institution", "speaker", "location").joinToString(" ") {
            row.radarStringOrNull(it).orEmpty()
        }.lowercase(Locale.ROOT)
        val values = ContentValues().apply {
            put("server", server)
            put("lecture_id", id)
            put("revision", revision)
            put("activity_date", date)
            put("start_time", row.radarStringOrNull("start_time"))
            put("search_text", search)
            put("payload", row.toString())
        }
        db.insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun knownLecture(id: String): JSONObject? {
        val server = activeKey() ?: return null
        return database.readableDatabase.rawQuery(
            "SELECT payload FROM lectures WHERE server=? AND lecture_id=?", arrayOf(server, id)
        ).use { if (it.moveToFirst()) JSONObject(it.getString(0)) else null }
    }

    fun localLectures(
        window: String = "next_week",
        q: String = "",
        offset: Int = 0,
        limit: Int = 40,
        rangeStart: String? = null,
        rangeEnd: String? = null,
    ): JSONObject {
        require(offset >= 0 && limit in 1..100)
        val results = JSONArray()
        val server = activeKey()
        var hasMore = false
        val today = LocalDate.now(SHANGHAI)
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val defaults = when (window) {
            "current_week", "this_week" -> monday to monday.plusDays(7)
            "next_week" -> monday.plusDays(7) to monday.plusDays(14)
            "future_30d", "future30" -> today to today.plusDays(30)
            "history" -> null
            else -> throw IllegalArgumentException("不支持的本地时间范围")
        }
        require((rangeStart == null) == (rangeEnd == null)) { "请选择完整的日期区间" }
        val range = if (rangeStart != null && rangeEnd != null) {
            (LocalDate.parse(rangeStart) to LocalDate.parse(rangeEnd)).also {
                require(it.first < it.second) { "日期区间无效" }
            }
        } else defaults
        if (server != null) {
            val selection = mutableListOf("server=?")
            val args = mutableListOf(server)
            if (range == null) {
                selection += "activity_date<?"
                args += today.toString()
            } else {
                selection += "activity_date>=? AND activity_date<?"
                args += listOf(range.first.toString(), range.second.toString())
            }
            val words = q.trim().lowercase(Locale.ROOT).split(Regex("\\s+")).filter(String::isNotBlank).take(12)
            words.forEach { word ->
                selection += "instr(search_text,?)>0"
                args += word
            }
            val order = if (window == "history") "activity_date DESC,start_time DESC" else
                "activity_date ASC,COALESCE(start_time,'99:99') ASC"
            args += listOf((limit + 1).toString(), offset.toString())
            val sql = "SELECT payload FROM lectures WHERE ${selection.joinToString(" AND ")} " +
                "ORDER BY $order,lecture_id LIMIT ? OFFSET ?"
            database.readableDatabase.rawQuery(sql, args.toTypedArray()).use { rows ->
                while (rows.moveToNext()) {
                    if (results.length() == limit) {
                        hasMore = true
                        break
                    }
                    results.put(JSONObject(rows.getString(0)))
                }
            }
        }
        return JSONObject().put("items", results).put("has_more", hasMore)
            .put("from", range?.first?.toString() ?: JSONObject.NULL)
            .put("to_exclusive", range?.second?.toString() ?: today.toString())
            .put("query_date", today.toString())
            .put("next_offset", if (hasMore) offset + results.length() else JSONObject.NULL)
    }

    fun activeCacheScope(): String? = activeKey()

    fun noticeCursor(scope: String? = activeKey()): String? = scope?.let { metadata(it, "notice_cursor") }

    fun saveNoticeCursor(cursor: String?, scope: String? = activeKey()) {
        scope?.let { writeMetadata(database.writableDatabase, it, "notice_cursor", cursor) }
    }

    fun hasSeenNotice(runId: String, scope: String? = activeKey()): Boolean =
        scope?.let { metadata(it, "notice_seen:$runId") } != null

    fun markNoticeSeen(runId: String, scope: String? = activeKey()) {
        scope?.let { writeMetadata(database.writableDatabase, it, "notice_seen:$runId", "1") }
    }

    private fun activeKey(): String? = synchronized(credentialLock) {
        connectionAddress().takeIf(String::isNotEmpty)?.let { address ->
            prefs.getString("connectionStorageKey", null) ?: radarDigest(address)
        }
    }

    private fun metadata(server: String, key: String, db: SQLiteDatabase = database.readableDatabase): String? =
        db.rawQuery("SELECT meta_value FROM metadata WHERE server=? AND meta_key=?", arrayOf(server, key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun writeMetadata(db: SQLiteDatabase, server: String, key: String, value: String?) {
        if (value == null) {
            db.delete("metadata", "server=? AND meta_key=?", arrayOf(server, key))
        } else {
            db.insertWithOnConflict("metadata", null, ContentValues().apply {
                put("server", server)
                put("meta_key", key)
                put("meta_value", value)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    internal data class StoredFile(
        val file: File,
        val version: Long,
        val sha256: String,
        val size: Long,
        val pinned: Boolean,
        val displayName: String?,
        val mediaType: String?,
    )

    internal fun storageDirectory(server: String): File = File(fileRoot, server).also {
        if (!it.isDirectory && !it.mkdirs()) throw IOException("无法创建讲座资料缓存")
    }

    internal fun storedFile(server: String, id: String): StoredFile? = database.readableDatabase.rawQuery(
        """SELECT filename,version,sha256,size,pinned,display_name,media_type
            FROM cached_files WHERE server=? AND file_id=?""", arrayOf(server, id)
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else {
            val entry = File(storageDirectory(server), cursor.getString(0))
            val size = cursor.getLong(3)
            if (!entry.isFile || entry.length() != size) null else
                StoredFile(entry, cursor.getLong(1), cursor.getString(2), size, cursor.getInt(4) == 1,
                    cursor.getString(5), cursor.getString(6))
        }
    }

    fun offlineFile(fileId: String): File? {
        val server = activeKey() ?: return null
        val item = storedFile(server, fileId) ?: return null
        touchFile(server, fileId)
        return item.file
    }

    fun offlineVersion(fileId: String): Long? = activeKey()?.let { storedFile(it, fileId)?.version }

    fun isPinned(fileId: String): Boolean = activeKey()?.let { storedFile(it, fileId)?.pinned } == true

    fun offlineMetadata(fileId: String): JSONObject? = activeKey()?.let { server ->
        storedFile(server, fileId)?.let { fileMetadata(server, fileId, it) }
    }

    fun pinnedFiles(): List<JSONObject> = synchronized(fileLock) {
        activeKey()?.let(::pinnedFiles).orEmpty()
    }

    private fun pinnedFiles(server: String): List<JSONObject> {
        val ids = database.readableDatabase.rawQuery(
            "SELECT file_id FROM cached_files WHERE server=? AND pinned=1 ORDER BY accessed_at DESC,file_id",
            arrayOf(server)
        ).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0)) }
        }
        return ids.mapNotNull { id -> storedFile(server, id)?.let { fileMetadata(server, id, it) } }
    }

    private fun fileMetadata(server: String, id: String, file: StoredFile): JSONObject {
        val olderMeta = if (file.displayName == null || file.mediaType == null) legacyFileMetadata(server, id, file.version) else null
        val name = file.displayName ?: olderMeta?.radarStringOrNull("filename") ?: file.file.name
        val media = file.mediaType ?: olderMeta?.radarStringOrNull("media_type")
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.file.extension.lowercase(Locale.ROOT))
            ?: "application/octet-stream"
        return JSONObject().put("kind", "file").put("file_id", id).put("version", file.version)
            .put("sha256", file.sha256).put("size_bytes", file.size).put("filename", name)
            .put("media_type", media).put("pinned", file.pinned)
            .put("content_path", "/api/v1/files/$id/content?version=${file.version}")
    }

    private fun legacyFileMetadata(server: String, id: String, version: Long): JSONObject? {
        fun matches(value: JSONObject): Boolean = value.optString("file_id") == id && value.optLong("version") == version
        cached(server, "file:$id")?.takeIf(::matches)?.let { return it }
        return database.readableDatabase.rawQuery(
            """SELECT payload FROM pages WHERE server=? AND (cache_key LIKE 'files:%' OR cache_key LIKE 'related-files:%')
                ORDER BY touched_at DESC LIMIT 64""", arrayOf(server)
        ).use { pages ->
            while (pages.moveToNext()) {
                val rows = JSONObject(pages.getString(0)).optJSONArray("items") ?: continue
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    if (matches(row)) return@use row
                }
            }
            null
        }
    }

    fun setPinned(fileId: String, pinned: Boolean) {
        activeKey()?.let { setPinned(it, fileId, pinned) }
    }

    internal fun setPinned(server: String, fileId: String, pinned: Boolean) = synchronized(fileLock) {
        val changed = database.writableDatabase.update("cached_files", ContentValues().apply {
            put("pinned", if (pinned) 1 else 0)
        }, "server=? AND file_id=?", arrayOf(server, fileId))
        if (pinned && changed == 0) throw IOException("请先下载资料")
    }

    internal fun touchFile(server: String, fileId: String) {
        database.writableDatabase.update("cached_files", ContentValues().apply {
            put("accessed_at", System.currentTimeMillis())
        }, "server=? AND file_id=?", arrayOf(server, fileId))
    }

    internal fun rememberFile(
        server: String, id: String, file: File, version: Long, sha: String, size: Long, pin: Boolean,
        name: String, mediaType: String,
    ) =
        synchronized(fileLock) {
            val previous = storedFile(server, id)
            val db = database.writableDatabase
            db.insertWithOnConflict("cached_files", null, ContentValues().apply {
                put("server", server)
                put("file_id", id)
                put("filename", file.name)
                put("version", version)
                put("sha256", sha)
                put("size", size)
                put("pinned", if (pin || previous?.pinned == true) 1 else 0)
                put("accessed_at", System.currentTimeMillis())
                put("display_name", name)
                put("media_type", mediaType)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            if (previous != null && previous.file != file) previous.file.delete()
            while (unPinnedBytes(db, server) > cacheLimitBytes() && trimOldest(db, server, id)) {
                // Each selection is a known unpinned cache file under the app's own root.
            }
        }

    fun cacheLimitBytes(): Long = prefs.getLong("cacheMaxBytes", DEFAULT_CACHE_BYTES)

    fun allowMeteredDownloads(): Boolean = prefs.getBoolean("allowMeteredDownloads", false)

    fun setAllowMeteredDownloads(allow: Boolean) {
        prefs.edit().putBoolean("allowMeteredDownloads", allow).apply()
    }

    internal fun requireDownloadNetwork() {
        if (allowMeteredDownloads()) return
        val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: throw IOException("无法识别下载网络")
        if (manager.isActiveNetworkMetered) throw IOException("请连接非计费网络下载新的资料")
    }

    fun cacheStats(): JSONObject = synchronized(fileLock) { stats(activeKey()) }

    private fun stats(server: String?): JSONObject {
        val result = JSONObject().put("ordinary_file_count", 0).put("ordinary_bytes", 0)
            .put("pinned_file_count", 0).put("pinned_bytes", 0).put("page_count", 0)
            .put("cache_limit_bytes", cacheLimitBytes())
        if (server == null) return result
        val db = database.readableDatabase
        db.rawQuery("SELECT pinned,COUNT(*),SUM(size) FROM cached_files WHERE server=? GROUP BY pinned",
            arrayOf(server)).use { rows ->
            while (rows.moveToNext()) {
                val prefix = if (rows.getInt(0) == 1) "pinned" else "ordinary"
                result.put("${prefix}_file_count", rows.getInt(1)).put("${prefix}_bytes", rows.getLong(2))
            }
        }
        db.rawQuery("SELECT COUNT(*) FROM pages WHERE server=?", arrayOf(server)).use { row ->
            if (row.moveToFirst()) result.put("page_count", row.getInt(0))
        }
        return result
    }

    fun clearOrdinaryCache(): JSONObject = synchronized(fileLock) {
        val server = activeKey() ?: return@synchronized stats(null).put("removed_files", 0).put("removed_pages", 0)
        val db = database.writableDatabase
        // Recover display metadata for pre-migration pinned files before clearing page cache.
        pinnedFiles(server).forEach { item ->
            db.update("cached_files", ContentValues().apply {
                put("display_name", item.getString("filename"))
                put("media_type", item.getString("media_type"))
            }, "server=? AND file_id=? AND pinned=1", arrayOf(server, item.getString("file_id")))
        }
        var files = 0
        while (trimOldest(db, server, "")) files += 1
        val pages = db.delete("pages", "server=?", arrayOf(server))
        stats(server).put("removed_files", files).put("removed_pages", pages)
    }

    fun setCacheLimitBytes(bytes: Long) = synchronized(fileLock) {
        require(bytes in 16L * 1024 * 1024..2L * 1024 * 1024 * 1024)
        prefs.edit().putLong("cacheMaxBytes", bytes).apply()
        val server = activeKey() ?: return@synchronized
        val db = database.writableDatabase
        while (unPinnedBytes(db, server) > bytes && trimOldest(db, server, "")) {
            // Only cache records that are explicitly unpinned are eligible.
        }
    }

    fun clearOneCachedFile(): Boolean = synchronized(fileLock) {
        val server = activeKey() ?: return@synchronized false
        trimOldest(database.writableDatabase, server, "")
    }

    private fun unPinnedBytes(db: SQLiteDatabase, server: String): Long = db.rawQuery(
        "SELECT COALESCE(SUM(size),0) FROM cached_files WHERE server=? AND pinned=0", arrayOf(server)
    ).use { it.moveToFirst(); it.getLong(0) }

    private fun trimOldest(db: SQLiteDatabase, server: String, excluded: String): Boolean {
        val item = db.rawQuery(
            """SELECT file_id, filename FROM cached_files WHERE server=? AND pinned=0 AND file_id<>?
                ORDER BY accessed_at ASC LIMIT 1""", arrayOf(server, excluded)
        ).use { if (it.moveToFirst()) it.getString(0) to it.getString(1) else null } ?: return false
        val file = File(storageDirectory(server), item.second)
        if (file.exists() && !file.delete()) return false
        db.delete("cached_files", "server=? AND file_id=? AND pinned=0", arrayOf(server, item.first))
        return true
    }

    private fun transaction(body: (SQLiteDatabase) -> Unit) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            body(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private class StoreDb(context: Context) : SQLiteOpenHelper(context, "lecture-radar.sqlite", null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE pages(server TEXT NOT NULL,cache_key TEXT NOT NULL,payload TEXT NOT NULL,
                touched_at INTEGER NOT NULL,PRIMARY KEY(server,cache_key))""")
            db.execSQL("""CREATE TABLE metadata(server TEXT NOT NULL,meta_key TEXT NOT NULL,meta_value TEXT NOT NULL,
                PRIMARY KEY(server,meta_key))""")
            listOf("lectures", "staged_lectures").forEach { table ->
                db.execSQL("""CREATE TABLE $table(server TEXT NOT NULL,lecture_id TEXT NOT NULL,revision INTEGER NOT NULL,
                    activity_date TEXT NOT NULL,start_time TEXT,search_text TEXT NOT NULL,payload TEXT NOT NULL,
                    PRIMARY KEY(server,lecture_id))""")
            }
            db.execSQL("CREATE INDEX lectures_by_date ON lectures(server,activity_date,start_time,lecture_id)")
            db.execSQL("""CREATE TABLE cached_files(server TEXT NOT NULL,file_id TEXT NOT NULL,filename TEXT NOT NULL,
                version INTEGER NOT NULL,sha256 TEXT NOT NULL,size INTEGER NOT NULL,pinned INTEGER NOT NULL,
                accessed_at INTEGER NOT NULL,display_name TEXT,media_type TEXT,PRIMARY KEY(server,file_id))""")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion == 1 && newVersion == 2) {
                db.execSQL("ALTER TABLE cached_files ADD COLUMN display_name TEXT")
                db.execSQL("ALTER TABLE cached_files ADD COLUMN media_type TEXT")
                retainLegacyFileNames(db)
            } else {
                throw IllegalStateException("Unsupported lecture cache migration")
            }
        }

        private fun retainLegacyFileNames(db: SQLiteDatabase) {
            db.rawQuery(
                """SELECT server,payload FROM pages WHERE cache_key LIKE 'file:%'
                    OR cache_key LIKE 'files:%' OR cache_key LIKE 'related-files:%' ORDER BY touched_at DESC""",
                null
            ).use { pages ->
                while (pages.moveToNext()) {
                    val server = pages.getString(0)
                    val page = runCatching { JSONObject(pages.getString(1)) }.getOrNull() ?: continue
                    val rows = page.optJSONArray("items") ?: JSONArray().put(page)
                    for (index in 0 until rows.length()) {
                        val item = rows.optJSONObject(index) ?: continue
                        val id = item.radarStringOrNull("file_id") ?: continue
                        val name = item.radarStringOrNull("filename") ?: continue
                        val media = item.radarStringOrNull("media_type") ?: continue
                        db.update("cached_files", ContentValues().apply {
                            put("display_name", name)
                            put("media_type", media)
                        }, "server=? AND file_id=? AND version=? AND display_name IS NULL",
                            arrayOf(server, id, item.optLong("version").toString()))
                    }
                }
            }
        }
    }
}
