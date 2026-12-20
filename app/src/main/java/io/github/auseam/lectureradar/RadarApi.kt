package io.github.auseam.lectureradar

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

class RadarHttpException(val status: Int, val code: String, val requestId: String?) :
    IOException("工作站请求失败 ($status / $code)")

private class InvalidDownload(message: String) : IOException(message)

class RadarApi internal constructor(
    private val store: RadarStore,
    private val openHttps: (URL) -> HttpsURLConnection,
    private val elapsedMillis: () -> Long,
) {
    constructor(store: RadarStore) : this(store, { it.openConnection() as HttpsURLConnection }, SystemClock::elapsedRealtime)

    private val validatedConnections = mutableMapOf<String, Long>()
    private val verificationLock = Any()

    companion object {
        private const val PREFIX = "/api/v1"
        private const val JSON_LIMIT = 4 * 1024 * 1024
        private const val ERROR_LIMIT = 64 * 1024
        private const val UPLOAD_LIMIT = 64L * 1024 * 1024
        private const val EVIDENCE_LIMIT = 24L * 1024 * 1024
        private const val PAGE_LIMIT = 100
        private const val SYNC_PAGES_LIMIT = 1000
        private const val VALIDATION_TIMEOUT_MS = 60_000L
        private val identifier = Regex("[A-Za-z0-9_-]{1,128}")
        private val digestPattern = Regex("[a-f0-9]{64}")
        private val requestKeyPattern = Regex("[A-Za-z0-9._:-]{8,128}")
        private val downloadLock = Any()
    }

    fun health(): JSONObject {
        val connection = store.connection()
        return validateHealth(connection, cacheResponse = true)
    }

    fun verifyAndSaveConnection(address: String, token: String?): JSONObject {
        val candidate = store.prepareConnection(address, token)
        val health = validateHealth(candidate.value, cacheResponse = false)
        store.putPage(candidate.value.storageKey, "health", health)
        store.activateConnection(candidate)
        return health
    }

    private fun validateHealth(connection: RadarConnection, cacheResponse: Boolean): JSONObject =
        synchronized(verificationLock) {
            validatedConnections.remove(connection.credentialKey)
            val result = json(connection, "$PREFIX/health", verifyVersion = false)
            if (result.opt("api_version") != "1") throw IOException("工作站 API 版本与本应用不兼容")
            if (result.optString("status") != "ok" || result.optString("time_zone") != "Asia/Shanghai" ||
                result.optJSONObject("refresh") == null || result.optJSONArray("capabilities") == null) {
                throw IOException("工作站健康响应不完整")
            }
            parseTimestamp(result, "server_time")
            validatedConnections[connection.credentialKey] = elapsedMillis()
            if (cacheResponse) store.putPage(connection.storageKey, "health", result)
            result
        }

    private fun requireCompatibility(connection: RadarConnection, fresh: Boolean = false): Unit = synchronized(verificationLock) {
        val last = validatedConnections[connection.credentialKey]
        val age = if (last == null) -1 else elapsedMillis() - last
        if (fresh || age !in 0 until VALIDATION_TIMEOUT_MS) validateHealth(connection, cacheResponse = true)
    }

    // A multi-page view publishes its cache only after all pages validate.
    internal fun windowPart(window: String, cursor: String?, scope: String): JSONObject {
        val connection = store.connection()
        if (connection.storageKey != scope) throw IOException("工作站连接已变化")
        return json(connection, route("lectures", "window" to window, "cursor" to cursor)).also(::validateWindow)
    }

    internal fun pendingPart(cursor: String?, scope: String): JSONObject {
        val connection = store.connection()
        if (connection.storageKey != scope) throw IOException("工作站连接已变化")
        return json(connection, route("lectures/pending", "cursor" to cursor)).also {
            validatePage(it) { row -> validateLecture(row, pending = true) }
        }
    }

    fun lectures(window: String, cursor: String? = null): JSONObject =
        cachedGet("lectures:$window:${cursor.orEmpty()}", route("lectures", "window" to window, "cursor" to cursor)) {
            validateWindow(it)
        }

    fun history(q: String = "", cursor: String? = null): JSONObject =
        cachedGet("history:$q:${cursor.orEmpty()}", route("lectures/history", "q" to q.optional(), "cursor" to cursor)) {
            validatePage(it) { row -> validateLecture(row, pending = false) }
        }

    fun pending(cursor: String? = null): JSONObject =
        cachedGet("pending:${cursor.orEmpty()}", route("lectures/pending", "cursor" to cursor)) {
            validatePage(it) { row -> validateLecture(row, pending = true) }
        }

    fun lecture(id: String): JSONObject = cachedGet("lecture:$id", "$PREFIX/lectures/${idPart(id)}") {
        validateLecture(it, pending = false)
        if (it.optString("lecture_id") != id) throw IOException("返回的讲座标识与请求不一致")
    }

    fun revisions(id: String, cursor: String? = null): JSONObject = cachedGet(
        "revisions:$id:${cursor.orEmpty()}", route("lectures/${idPart(id)}/revisions", "cursor" to cursor)
    ) { page ->
        validatePage(page) { row ->
            val lecture = row.optJSONObject("lecture") ?: throw IOException("历史修订缺少讲座")
            validateLecture(lecture, pending = false)
            if (lecture.optString("lecture_id") != id) throw IOException("历史修订标识错误")
        }
    }

    fun files(parentId: String? = null, q: String = "", cursor: String? = null): JSONObject =
        cachedGet("files:${parentId.orEmpty()}:$q:${cursor.orEmpty()}",
            route("files", "parent_id" to parentId, "q" to q.optional(), "cursor" to cursor), ::validateFiles)

    fun relatedFiles(lectureId: String, cursor: String? = null): JSONObject = cachedGet(
        "related-files:$lectureId:${cursor.orEmpty()}", route("files", "lecture_id" to idPart(lectureId), "cursor" to cursor),
        ::validateFiles,
    )

    fun file(id: String): JSONObject = cachedGet("file:$id", "$PREFIX/files/${idPart(id)}") {
        validateFile(it)
        if (it.optString("file_id", it.optString("directory_id")) != id) throw IOException("资料标识与请求不一致")
    }

    fun settings(): JSONObject = cachedGet("settings", "$PREFIX/settings/refresh", ::validateSettings)

    fun setSchedule(weekday: Int, time: String, enabled: Boolean, revision: Int): JSONObject {
        val connection = store.connection()
        val data = JSONObject().put("weekday", weekday).put("time", time).put("time_zone", "Asia/Shanghai")
            .put("enabled", enabled)
        return json(connection, "$PREFIX/settings/refresh", "PUT", data, mapOf("If-Match" to "\"$revision\""))
            .also {
                validateSettings(it)
                store.putPage(connection.storageKey, "settings", it)
            }
    }

    fun refresh(mode: String = "full", sourceIds: List<String> = emptyList(), key: String = UUID.randomUUID().toString()): JSONObject {
        val body = JSONObject().put("mode", mode).put("source_ids", JSONArray(sourceIds))
        return json(store.connection(), "$PREFIX/refresh", "POST", body, idempotency(key))
    }

    fun refreshStatus(runId: String? = null): JSONObject {
        val id = runId?.let(::idPart) ?: "latest"
        return cachedGet("refresh:$id", "$PREFIX/refresh/$id") {
            if (it.optString("status") !in setOf("queued", "running", "success", "partial", "failed", "no_run")) {
                throw IOException("工作站刷新状态无法识别")
            }
        }
    }

    fun notifications(cursor: String? = null, scope: String? = null): JSONObject {
        val connection = store.connection()
        if (scope != null && connection.storageKey != scope) throw IOException("通知的工作站已变化")
        return json(connection, route("notifications", "cursor" to cursor)).also {
            validatePage(it) { row ->
                if (row.radarStringOrNull("refresh_run_id") == null ||
                    row.optString("status") !in setOf("success", "partial", "failed")) throw IOException("通知数据无效")
            }
        }
    }

    fun submitSharedText(text: String, key: String = UUID.randomUUID().toString()): JSONObject {
        val value = text.trim()
        require(value.isNotEmpty()) { "分享内容为空" }
        val isLink = value.startsWith("https://") || value.startsWith("http://")
        val body = if (isLink && value.none(Char::isWhitespace)) {
            JSONObject().put("kind", "url").put("url", value)
        } else {
            JSONObject().put("kind", "text").put("text", value)
        }
        return json(store.connection(), "$PREFIX/inbox", "POST", body, idempotency(key))
    }

    fun submitSharedFile(
        filename: String, mime: String, content: InputStream, key: String = UUID.randomUUID().toString(),
    ): JSONObject = content.use { source ->
        require(mime in setOf("image/jpeg", "image/png", "application/pdf")) { "请选择 JPEG、PNG 或 PDF" }
        val attachment = filename.substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it == '"' || it == '\r' || it == '\n' || it.code < 32 }.take(159)
        require(attachment.isNotBlank()) { "无法读取附件名称" }
        val connection = store.connection()
        val boundary = "lecture-" + UUID.randomUUID()
        val headers = idempotency(key) + ("Content-Type" to "multipart/form-data; boundary=$boundary")
        requireCompatibility(connection, fresh = true)
        onConnection(connection, "$PREFIX/inbox", "POST", headers) { http ->
            http.doOutput = true
            http.setChunkedStreamingMode(64 * 1024)
            http.outputStream.use { output ->
                val prefix = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$attachment\"\r\n" +
                    "Content-Type: $mime\r\n\r\n"
                output.write(prefix.toByteArray(Charsets.UTF_8))
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > UPLOAD_LIMIT) throw IOException("分享附件超过工作站上传限额")
                    output.write(buffer, 0, count)
                }
                output.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
            }
            jsonBody(http)
        }
    }

    fun sync(): JSONObject = synchronized(RadarStore.syncLock) {
        val connection = store.connection()
        requireCompatibility(connection, fresh = true)
        val oldCursor = store.syncCursor(connection.storageKey)
        store.beginSync(connection.storageKey)
        try {
            try {
                fetchSync(connection, oldCursor, initial = oldCursor == null, explicitSnapshot = false)
            } catch (error: RadarHttpException) {
                if (error.status != 410 || oldCursor == null) throw error
                store.beginSync(connection.storageKey)
                fetchSync(connection, oldCursor, initial = true, explicitSnapshot = true)
            }
        } finally {
            runCatching { store.abandonSync(connection.storageKey) }
        }
    }

    private fun fetchSync(connection: RadarConnection, oldCursor: String?, initial: Boolean, explicitSnapshot: Boolean): JSONObject {
        val endpoint = if (explicitSnapshot) "sync/snapshot" else "sync"
        var pageCursor: String? = if (initial) null else oldCursor
        var snapshotId: String? = null
        var total = 0
        val seen = mutableSetOf<String>()
        repeat(SYNC_PAGES_LIMIT) {
            val page = json(
                connection, route(endpoint, "limit" to PAGE_LIMIT.toString(), "cursor" to pageCursor),
                verifyVersion = false,
            )
            val snapshot = page.radarStringOrNull("snapshot_id") ?: throw IOException("同步快照标识缺失")
            if (snapshotId == null) snapshotId = snapshot
            if (snapshot != snapshotId) throw IOException("同步过程中快照发生变化，请重试")
            val refresh = page.optJSONObject("refresh") ?: throw IOException("同步响应缺少快照状态")
            if (initial && refresh.radarStringOrNull("valid_snapshot_at") == null) {
                throw IOException("工作站尚无有效快照，已保留本地讲座")
            }
            if (initial) parseTimestamp(refresh, "valid_snapshot_at")
            val items = validatePage(page) { row ->
                val lecture = row.optJSONObject("lecture") ?: throw IOException("同步明细缺少讲座")
                validateLecture(lecture, pending = false)
            }
            store.stagePage(connection.storageKey, items)
            total += items.length()
            if (!page.optBoolean("has_more")) {
                val next = page.radarStringOrNull(if (initial) "sync_cursor" else "next_cursor")
                    ?: throw IOException("同步游标缺失")
                val state = JSONObject().put("snapshot_id", snapshot).put("total_items", total)
                    .put("server_time", page.opt("server_time") ?: JSONObject.NULL)
                    .put("refresh", page.opt("refresh") ?: JSONObject.NULL)
                store.finishSync(connection.storageKey, oldCursor, next, initial, state)
                return state
            }
            val next = page.radarStringOrNull("next_cursor") ?: throw IOException("分页游标缺失")
            if (next == pageCursor || !seen.add(next)) throw IOException("同步分页出现重复游标")
            pageCursor = next
        }
        throw IOException("同步分页超过本次处理上限")
    }

    fun downloadFile(item: JSONObject, pin: Boolean = false): File = synchronized(downloadLock) {
        val id = idPart(item.getString("file_id"))
        val version = item.getLong("version")
        val sha = item.getString("sha256").lowercase(Locale.ROOT)
        val expectedSize = item.getLong("size_bytes")
        require(item.optString("kind") == "file" && version > 0 && expectedSize >= 0 && digestPattern.matches(sha)) {
            "资料版本或校验信息无效"
        }
        val currentScope = store.activeCacheScope()
        if (currentScope != null) {
            store.storedFile(currentScope, id)?.let { cached ->
                if (cached.version == version && cached.sha256 == sha && cached.size == expectedSize) {
                    store.touchFile(currentScope, id)
                    if (pin) store.setPinned(currentScope, id, true)
                    return@synchronized cached.file
                }
            }
        }
        val connection = store.connection()
        if (connection.storageKey != currentScope) throw IOException("工作站连接已变化，请刷新资料")
        val expectedPath = "$PREFIX/files/$id/content?version=$version"
        if (item.radarStringOrNull("content_path") != expectedPath) throw IOException("资料下载地址不匹配")
        val name = item.getString("filename")
        val media = item.optString("media_type", "application/octet-stream")
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val safeSuffix = extension.takeIf { it.matches(Regex("[a-z0-9]{1,12}")) }.orEmpty()
        val storedName = radarDigest(id).take(24) + "-$version-$sha" + if (safeSuffix.isEmpty()) "" else ".$safeSuffix"
        try {
            verifiedDownload(connection, expectedPath, id, version, sha, expectedSize, pin, name, media) { storedName }
        } catch (error: RadarHttpException) {
            if (error.status == 410 && store.activeCacheScope() == connection.storageKey) runCatching { file(id) }
            throw error
        }
    }

    fun downloadEvidence(sha: String): File = synchronized(downloadLock) {
        require(digestPattern.matches(sha)) { "证据校验标识无效" }
        val id = "evidence:$sha"
        val currentScope = store.activeCacheScope()
        if (currentScope != null) {
            store.storedFile(currentScope, id)?.let { cached ->
                store.touchFile(currentScope, id)
                return@synchronized cached.file
            }
        }
        val connection = store.connection()
        if (connection.storageKey != currentScope) throw IOException("工作站连接已变化，请刷新证据")
        verifiedDownload(connection, "$PREFIX/evidence/$sha/content", id, 1, sha, null, false, null, null) { contentType ->
            val suffix = when (contentType) {
                "image/jpeg" -> "jpg"
                "image/png" -> "png"
                else -> throw IOException("证据不是可显示的海报图片")
            }
            "evidence-$sha.$suffix"
        }
    }

    private fun verifiedDownload(
        connection: RadarConnection,
        path: String,
        id: String,
        version: Long,
        sha: String,
        expectedSize: Long?,
        pin: Boolean,
        displayName: String?,
        mediaType: String?,
        targetName: (String) -> String,
    ): File {
        store.requireDownloadNetwork()
        requireCompatibility(connection)
        val directory = store.storageDirectory(connection.storageKey)
        val limit = expectedSize ?: EVIDENCE_LIMIT
        val temporary = if (expectedSize == null) File.createTempFile(".lecture-", ".download", directory)
        else File(directory, ".partial-${radarDigest("$id|$version|$sha")}")
        val previous = temporary.length().takeIf { it in 1L until limit && expectedSize != null } ?: 0L
        if (expectedSize != null && expectedSize - previous >= directory.usableSpace) throw IOException("本机存储空间不足")
        val headers = mutableMapOf("Accept" to "application/octet-stream", "Accept-Encoding" to "identity")
        if (previous > 0) {
            headers["Range"] = "bytes=$previous-"
            headers["If-Range"] = "\"$sha\""
        }
        try {
            return onConnection(connection, path, "GET", headers) { http ->
                verifyStatus(http)
                if (http.getHeaderField("ETag") != "\"$sha\"") {
                    throw InvalidDownload("资料已变化，请刷新后重试")
                }
                val resumeAt = when (http.responseCode) {
                    200 -> 0L
                    206 -> {
                        if (expectedSize == null || previous <= 0 ||
                            http.getHeaderField("Content-Range") != "bytes $previous-${expectedSize - 1}/$expectedSize") {
                            throw InvalidDownload("工作站返回的续传范围无效")
                        }
                        previous
                    }
                    else -> throw InvalidDownload("工作站返回的下载状态无效")
                }
                val length = http.contentLengthLong
                if (length > limit - resumeAt || expectedSize != null && length >= 0 && length != expectedSize - resumeAt) {
                    throw InvalidDownload("工作站返回的资料长度与已登记版本不一致")
                }
                val contentType = http.contentType.orEmpty().substringBefore(';').lowercase(Locale.ROOT)
                val name = targetName(contentType)
                val digest = MessageDigest.getInstance("SHA-256")
                var count = resumeAt
                if (resumeAt > 0) {
                    temporary.inputStream().use { old ->
                        val buffer = ByteArray(128 * 1024)
                        var remaining = resumeAt
                        while (remaining > 0) {
                            val bytes = old.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                            if (bytes <= 0) throw InvalidDownload("本机续传缓存不完整")
                            digest.update(buffer, 0, bytes)
                            remaining -= bytes
                        }
                    }
                }
                http.inputStream.use { input ->
                    java.io.FileOutputStream(temporary, resumeAt > 0).use { output ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            val lengthRead = input.read(buffer)
                            if (lengthRead < 0) break
                            count += lengthRead
                            if (count > limit) throw InvalidDownload("下载超过已登记的资料大小")
                            digest.update(buffer, 0, lengthRead)
                            output.write(buffer, 0, lengthRead)
                        }
                        output.fd.sync()
                    }
                }
                if (expectedSize != null && count != expectedSize || length >= 0 && count - resumeAt != length) {
                    throw IOException("下载尚未完成，可重试续传")
                }
                if (digest.digest().radarHex() != sha) throw InvalidDownload("下载未通过完整性校验")
                val destination = File(directory, name)
                if (!temporary.renameTo(destination)) throw IOException("无法保存已校验的资料")
                store.rememberFile(connection.storageKey, id, destination, version, sha, count, pin,
                    displayName ?: name, mediaType ?: contentType)
                destination
            }
        } catch (error: RadarHttpException) {
            if (error.status in 400..499) temporary.delete()
            throw error
        } catch (error: InvalidDownload) {
            temporary.delete()
            throw error
        } finally {
            if (expectedSize == null && temporary.exists()) temporary.delete()
        }
    }

    private fun validatePage(page: JSONObject, validateItem: (JSONObject) -> Unit): JSONArray {
        val items = page.optJSONArray("items") ?: throw IOException("工作站分页缺少项目")
        val hasMore = page.opt("has_more") as? Boolean ?: throw IOException("工作站分页状态无效")
        if (hasMore && (items.length() == 0 || page.radarStringOrNull("next_cursor") == null)) {
            throw IOException("工作站缺少下一页游标")
        }
        for (i in 0 until items.length()) {
            validateItem(items.optJSONObject(i) ?: throw IOException("工作站列表明细无法读取"))
        }
        return items
    }

    private fun validateLecture(lecture: JSONObject, pending: Boolean) {
        val lectureId = lecture.radarStringOrNull("lecture_id")
        val verification = lecture.radarStringOrNull("verification")
        if (lectureId == null || !identifier.matches(lectureId) || verification !in setOf("verified", "pending")
            || lecture.optString("timezone") != "Asia/Shanghai") {
            throw IOException("讲座记录的格式无效")
        }
        if (!pending) {
            if (verification != "verified" || lecture.optInt("revision") <= 0 || lecture.radarStringOrNull("title") == null) {
                throw IOException("工作站未返回有效的已核验讲座")
            }
            parseDate(lecture, "activity_date")
        }
    }

    private fun validateFiles(page: JSONObject) {
        validatePage(page, ::validateFile)
    }

    private fun validateFile(item: JSONObject) {
        when (item.radarStringOrNull("kind")) {
            "directory" -> {
                if (!identifier.matches(item.optString("directory_id")) || item.radarStringOrNull("display_name") == null) {
                    throw IOException("工作站资料目录无效")
                }
            }
            "file" -> {
                if (!identifier.matches(item.optString("file_id")) || item.optLong("version") <= 0
                    || item.optLong("size_bytes", -1) < 0 || !digestPattern.matches(item.optString("sha256"))
                    || item.radarStringOrNull("filename") == null || item.radarStringOrNull("content_path") == null) {
                    throw IOException("工作站资料元数据无效")
                }
            }
            else -> throw IOException("工作站资料类型不可识别")
        }
    }

    private fun validateSettings(value: JSONObject) {
        if (value.optInt("weekday") !in 1..7 || value.optInt("revision") <= 0
            || value.opt("enabled") !is Boolean || value.optString("time_zone") != "Asia/Shanghai"
            || !Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]").matches(value.optString("time"))) {
            throw IOException("工作站周计划格式无效")
        }
    }

    private fun validateWindow(page: JSONObject) {
        val start = parseDate(page, "from")
        val end = parseDate(page, "to_exclusive")
        if (end <= start || page.optString("time_zone") != "Asia/Shanghai" || page.optJSONObject("refresh") == null) {
            throw IOException("工作站讲座日期区间无效")
        }
        val queryDate = parseTimestamp(page, "server_time").atZoneSameInstant(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate()
        validatePage(page) { row ->
            validateLecture(row, pending = false)
            val date = parseDate(row, "activity_date")
            if (date < start || date >= end) throw IOException("工作站返回了区间外的讲座")
        }
        page.put("query_date", queryDate.toString())
    }

    private fun parseDate(value: JSONObject, field: String): LocalDate = try {
        LocalDate.parse(value.getString(field))
    } catch (_: Exception) {
        throw IOException("工作站日期无效")
    }

    private fun parseTimestamp(value: JSONObject, field: String): OffsetDateTime = try {
        OffsetDateTime.parse(value.getString(field))
    } catch (_: Exception) {
        throw IOException("工作站时间戳无效")
    }

    private fun cachedGet(key: String, path: String, validate: (JSONObject) -> Unit): JSONObject {
        val connection = store.connection()
        return json(connection, path).also {
            validate(it)
            store.putPage(connection.storageKey, key, it)
        }
    }

    private fun json(
        connection: RadarConnection, path: String, method: String = "GET", body: JSONObject? = null,
        headers: Map<String, String> = emptyMap(),
        verifyVersion: Boolean = true,
    ): JSONObject {
        if (verifyVersion) requireCompatibility(connection, fresh = method != "GET")
        return onConnection(connection, path, method, mapOf("Accept" to "application/json") + headers) { http ->
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                http.setFixedLengthStreamingMode(bytes.size)
                http.outputStream.use { it.write(bytes) }
            }
            jsonBody(http)
        }
    }

    private fun jsonBody(http: HttpsURLConnection): JSONObject {
        verifyStatus(http)
        val text = http.inputStream.use { readLimited(it, JSON_LIMIT) }
        return try {
            val reader = JSONTokener(text)
            val parsed = reader.nextValue() as? JSONObject ?: throw IOException("工作站返回了无效数据")
            if (reader.nextClean() != '\u0000') throw IOException("工作站返回了无效数据")
            parsed
        } catch (_: org.json.JSONException) {
            throw IOException("工作站返回了无效数据")
        }
    }

    private fun verifyStatus(http: HttpsURLConnection) {
        val status = http.responseCode
        if (status in 200..299) return
        val problem = runCatching { http.errorStream?.use { JSONObject(readLimited(it, ERROR_LIMIT)) } }.getOrNull()
        val safeCode = problem?.optString("code")?.takeIf { it.matches(Regex("[A-Z0-9_]{1,80}")) } ?: "HTTP_ERROR"
        val requestId = http.getHeaderField("X-Request-ID")?.takeIf { identifier.matches(it) }
        throw RadarHttpException(status, safeCode, requestId)
    }

    private fun <T> onConnection(
        connection: RadarConnection, path: String, method: String, headers: Map<String, String>, body: (HttpsURLConnection) -> T,
    ): T {
        val requested = URI(path)
        if (!requested.path.startsWith("$PREFIX/") || requested.isAbsolute || requested.rawAuthority != null ||
            requested.rawFragment != null || requested.path != requested.normalize().path) {
            throw IOException("工作站请求地址无效")
        }
        val url = URI(connection.address + path).toURL()
        val http = openHttps(url)
        try {
            http.instanceFollowRedirects = false
            http.requestMethod = method
            http.connectTimeout = 8_000
            http.readTimeout = 20_000
            http.useCaches = false
            http.setRequestProperty("Authorization", "Bearer " + connection.token)
            headers.forEach { (name, value) -> http.setRequestProperty(name, value) }
            return body(http)
        } finally {
            http.disconnect()
        }
    }

    private fun route(path: String, vararg options: Pair<String, String?>): String {
        val query = options.filter { it.second != null }.joinToString("&") { (name, value) ->
            "$name=" + URLEncoder.encode(value, Charsets.UTF_8.name())
        }
        return "$PREFIX/$path" + if (query.isEmpty()) "" else "?$query"
    }

    private fun idPart(id: String): String {
        require(identifier.matches(id)) { "记录标识无效" }
        return id
    }

    private fun idempotency(key: String): Map<String, String> {
        require(requestKeyPattern.matches(key)) { "请求标识无效" }
        return mapOf("Idempotency-Key" to key)
    }

    private fun String.optional(): String? = takeIf(String::isNotBlank)

    private fun readLimited(input: InputStream, limit: Int): String {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (bytes.size() + count > limit) throw IOException("工作站响应过大")
            bytes.write(buffer, 0, count)
        }
        return bytes.toString(Charsets.UTF_8.name())
    }
}
