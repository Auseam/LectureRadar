package io.github.auseam.lectureradar

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RadarNetworkCacheTest {
    private val base = "https://first.fixture.invalid"
    private val backup = "https://second.fixture.invalid"
    private val checkedAt = "2026-12-12T08:00:00+08:00"
    private val store = RadarStore(RuntimeEnvironment.getApplication()) {
        SecretKeySpec(ByteArray(32) { 7 }, "AES")
    }
    private var clock = 100_000L
    private val requests = mutableListOf<String>()
    private lateinit var response: (FakeHttps) -> Reply

    private fun api(): RadarApi = RadarApi(store, { url ->
        FakeHttps(url) { request ->
            requests += "${request.requestMethod} ${request.url.path}"
            response(request)
        }
    }, { clock })

    @Test fun interruptedMultiPageReadPreservesOldSnapshotAndCommitsPagesTogether() {
        response = { request ->
            if (request.url.path.endsWith("/health")) wire(health("1"))
            else if (request.url.query.contains("cursor")) throw IOException("offline")
            else wire(window(lecture("new")).put("has_more",true).put("next_cursor","second"))
        }
        val api = api()
        api.verifyAndSaveConnection(base,"test")
        val scope = store.activeCacheScope()!!
        val key = "lectures:next_week:"
        fun cachedId(k: String) = store.cached(k)!!.objects("items").single().str("lecture_id")
        store.putPages(scope,mapOf(key to window(lecture("old")),key+"second" to window(lecture("old2"))))
        val first = api.windowPart("next_week",null,scope)
        expectIo { api.windowPart("next_week","second",scope) }
        assertEquals("old",cachedId(key))
        assertEquals("old2",cachedId(key+"second"))
        expectIo { api.windowPart("next_week",null,"different connection") }
        store.putPages(scope,mapOf(key to first,key+"second" to window(lecture("new2"))))
        assertEquals("new",cachedId(key))
        assertEquals("new2",cachedId(key+"second"))
    }

    @Test fun voteWhileRefreshingUsesFreshPoolEvenAfterOpeningAnotherTabOffline() {
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
        val end = today.plusDays(30)
        fun event(id: String, title: String, day: Long) = lecture(id).put("activity_date",today.plusDays(day).toString())
            .put("event_status","announced").put("start_time","12:00").put("title",title)
        val music = event("m","钢琴独奏会",1)
        val fresh = event("b","青铜器与考古",2)
        val conflict = event("c","出生队列",3)
        fun feed(vararg items: JSONObject) = window(music).put("items",JSONArray(items.toList()))
            .put("from",today.toString()).put("to_exclusive",end.toString())
        val started = java.util.concurrent.CountDownLatch(1)
        val proceed = java.util.concurrent.CountDownLatch(1)
        response = { request ->
            when (request.url.path) {
                "/api/v1/health" -> wire(health("1"))
                "/api/v1/lectures" -> {
                    started.countDown()
                    check(proceed.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    wire(feed(music,fresh,conflict))
                }
                "/api/v1/lectures/pending" -> wire(feed(event("c","出生队列",3).put("start_time","16:00")))
                else -> error("Unexpected API request")
            }
        }
        val live = api()
        live.verifyAndSaveConnection(base,"fixture")
        val scope = store.activeCacheScope()!!
        store.putPage(scope,"lectures:future_30d:",feed(music))
        val offline = RadarApi(store,{ throw IOException("offline") },{0L})
        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java)
        controller.create()
        val activity = controller.get()
        fun nodes(view: android.view.View): List<android.view.View> = listOf(view) + if (view is android.view.ViewGroup)
            (0 until view.childCount).flatMap { nodes(view.getChildAt(it)) } else emptyList()
        fun labels() = nodes(activity.body).filterIsInstance<android.widget.TextView>()
        fun await(label: String) {
            repeat(350) {
                org.robolectric.Shadows.shadowOf(activity.mainLooper).idle()
                if (labels().any { it.text == label }) return
                Thread.sleep(10)
            }
            throw AssertionError("Missing "+label+" in "+labels().map { it.text })
        }
        try {
            activity.store = store
            activity.api = offline
            activity.firstSetup = false
            activity.window = INTERESTS
            activity.switch(Page("lectures"))
            await("换个领域 · 音乐")
            activity.api = live
            activity.reloadCatalogue!!.invoke()
            assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS))
            labels().first { it.text=="感兴趣" }.performClick()
            assertTrue(PreferenceBook(activity,scope).read("m")!!.positive)
            await("音乐")
            proceed.countDown()
            await("换个领域 · 历史")
            assertFalse(labels().any { it.text=="出生队列" || it.text=="换个领域 · 音乐" })
            // The regular future-30-day tab has downloaded only a different first page.
            store.putPage(scope,"lectures:future_30d:",feed(music).put("has_more",true).put("next_cursor","missing"))
            activity.api = offline
            activity.showPage()
            await("换个领域 · 历史")
            assertFalse(labels().any { it.text=="出生队列" })
            assertTrue(labels().any { it.text=="音乐" })
        } finally {
            proceed.countDown()
            controller.destroy()
        }
    }

    @Test fun incompatibleVersionBlocksBusinessAndKeepsCachedWindow() {
        var version = "1"
        response = {
            when (it.url.path) {
                "/api/v1/health" -> wire(health(version))
                "/api/v1/lectures" -> wire(window(lecture("before")))
                else -> error("unexpected path ${it.url.path}")
            }
        }
        val api = api()
        api.verifyAndSaveConnection(base, "authorized-fixture-a")
        api.lectures("next_week")
        assertEquals("before", store.cached("lectures:next_week:")!!.getJSONArray("items").getJSONObject(0).getString("lecture_id"))
        version = "2"
        expectIo { api.refresh() } // Writes revalidate even inside the read compatibility lease.
        assertFalse(requests.any { it.endsWith("/refresh") })
        val readRequests = requests.count { it.endsWith("/lectures") }
        clock += 90_000
        expectIo { api.lectures("next_week") }
        expectIo { api().lectures("next_week") } // Fresh instance cannot inherit a disk health authorization.
        assertEquals(readRequests, requests.count { it.endsWith("/lectures") })
        assertNotNull(store.cached("lectures:next_week:"))
    }

    @Test fun failedCandidatePreservesOldConnectionAndCredentialsPartitionCaches() {
        response = { reply ->
            val bearer = reply.getRequestProperty("Authorization")
            val supported = reply.url.host == "first.fixture.invalid" && bearer != "Bearer invalid-fixture"
            wire(health(if (supported) "1" else "2"))
        }
        val api = api()
        api.verifyAndSaveConnection(base, "authorized-fixture-a")
        val oldScope = store.activeCacheScope()!!
        store.putPage(oldScope, "saved", JSONObject().put("marker", true))
        expectIo { api.verifyAndSaveConnection(backup, "invalid-fixture") }
        assertEquals(base, store.connectionAddress())
        assertEquals(oldScope, store.activeCacheScope())
        assertTrue(store.cached("saved")!!.getBoolean("marker"))
        api.verifyAndSaveConnection(base, "authorized-fixture-b")
        assertNotEquals(oldScope, store.activeCacheScope())
        assertTrue(store.cached("saved") == null)
        api.verifyAndSaveConnection(base, "authorized-fixture-a")
        assertEquals(oldScope, store.activeCacheScope())
        assertTrue(store.cached("saved")!!.getBoolean("marker"))
    }

    @Test fun expiredCursorCannotReplaceValidOfflineDataWithEmptyDatabase() {
        var restarted = false
        response = { request ->
            when (request.url.path) {
                "/api/v1/health" -> wire(health("1"))
                "/api/v1/sync" -> if (!restarted) wire(syncPage(lecture("authority"), "epoch-a", "old-cursor"))
                else wire(JSONObject().put("code", "SYNC_CURSOR_EXPIRED"), status = 410)
                "/api/v1/sync/snapshot" -> wire(syncPage(null, "epoch-b", "new-cursor", valid = false))
                else -> error("unexpected path")
            }
        }
        val api = api()
        api.verifyAndSaveConnection(base, "authorized-fixture-a")
        api.sync()
        val scope = store.activeCacheScope()!!
        assertEquals("old-cursor", store.syncCursor(scope))
        restarted = true
        expectIo { api.sync() }
        assertEquals("old-cursor", store.syncCursor(scope))
        assertNotNull(store.knownLecture("authority"))
        val local = store.localLectures("next_week", rangeStart = "2026-12-14", rangeEnd = "2026-12-21")
        assertEquals("2026-12-14", local.getString("from"))
        assertEquals("2026-12-21", local.getString("to_exclusive"))
        assertEquals(1, local.getJSONArray("items").length())
        val following = store.localLectures("next_week", rangeStart = "2026-12-21", rangeEnd = "2026-12-28")
        assertEquals(0, following.getJSONArray("items").length())
    }

    @Test fun malformedLaterPageKeepsPreviousWindowAndIncompleteFullSyncUnpublished() {
        var broken = false
        response = { request ->
            when (request.url.path) {
                "/api/v1/health" -> wire(health("1"))
                "/api/v1/lectures" -> if (broken) wire(JSONObject().put("has_more", false)) else wire(window(lecture("good")))
                "/api/v1/sync" -> if (!request.url.query.orEmpty().contains("cursor=")) {
                    wire(syncPage(lecture("unpublished"), "same", "final-cursor")
                        .put("has_more", true).put("next_cursor", "broken-page"))
                } else wire(syncPage(lecture("other"), "changed", "final-cursor"))
                else -> error("unexpected path")
            }
        }
        val api = api()
        api.verifyAndSaveConnection(base, "authorized-fixture-a")
        api.lectures("next_week")
        broken = true
        expectIo { api.lectures("next_week") }
        val cached = store.cached("lectures:next_week:")!!
        assertEquals("2026-12-14", cached.getString("from"))
        assertEquals("2026-12-12", cached.getString("query_date"))
        assertEquals("good", cached.getJSONArray("items").getJSONObject(0).getString("lecture_id"))
        expectIo { api.sync() }
        assertTrue(store.knownLecture("unpublished") == null)
        assertTrue(store.syncCursor(store.activeCacheScope()!!) == null)
    }

    @Test fun oldPinnedFileKeepsNameAndMediaAcrossOrdinaryCacheClearingAndFailedUpdate() {
        var attempt = 0
        val bytes = "bigger-file".toByteArray()
        val item = file("document", 2, "新笔记.md", "text/markdown", bytes)
        val stale = file("document", 3, "未来文件.pdf", "application/pdf", "later".toByteArray())
        val sha = item.getString("sha256")
        response = { request ->
            when {
                request.url.path == "/api/v1/health" -> wire(health("1"))
                request.url.path == "/api/v1/files/document" -> wire(stale)
                request.url.query == "version=3" -> wire(JSONObject().put("code", "FILE_VERSION_UNAVAILABLE"), status = 410)
                request.url.path == "/api/v1/files/document/content" -> {
                    attempt += 1
                    if (attempt == 1) Reply(200, bytes.copyOf(4), mapOf("ETag" to "\"$sha\"",
                        "Content-Type" to "text/markdown", "Content-Length" to bytes.size.toString()))
                    else {
                        assertEquals("bytes=4-", request.getRequestProperty("Range"))
                        assertEquals("\"$sha\"", request.getRequestProperty("If-Range"))
                        val tail = bytes.copyOfRange(4, bytes.size)
                        Reply(206, tail, mapOf("ETag" to "\"$sha\"", "Content-Type" to "text/markdown",
                            "Content-Length" to tail.size.toString(), "Content-Range" to "bytes 4-${bytes.lastIndex}/${bytes.size}"))
                    }
                }
                else -> error("unexpected path")
            }
        }
        val api = api()
        api.verifyAndSaveConnection(base, "authorized-fixture-a")
        store.setAllowMeteredDownloads(true)
        val scope = store.activeCacheScope()!!
        val preceding = File(store.storageDirectory(scope), "previous.pdf").apply { writeText("old") }
        store.rememberFile(scope, "document", preceding, 1, sha(preceding.readBytes()), preceding.length(), true,
            "原来.pdf", "application/pdf")
        val ordinary = File(store.storageDirectory(scope), "cache.txt").apply { writeText("ordinary") }
        store.rememberFile(scope, "ordinary", ordinary, 1, sha(ordinary.readBytes()), ordinary.length(), false,
            "临时.txt", "text/plain")
        expectIo { api.downloadFile(item) }
        assertEquals(1L, store.offlineVersion("document"))
        assertEquals("原来.pdf", store.offlineMetadata("document")!!.getString("filename"))
        val got = api.downloadFile(item)
        assertTrue(bytes.contentEquals(got.readBytes()))
        expectIo { api.downloadFile(stale) }
        val stats = store.clearOrdinaryCache()
        assertEquals(1, stats.getInt("removed_files"))
        assertEquals(1, stats.getInt("pinned_file_count"))
        val pinned = store.pinnedFiles().single()
        assertEquals(2, pinned.getInt("version"))
        assertEquals("新笔记.md", pinned.getString("filename"))
        assertEquals("text/markdown", pinned.getString("media_type"))
        assertNotNull(store.offlineFile("document"))
    }

    private fun health(version: String) = JSONObject().put("status", "ok").put("api_version", version)
        .put("server_time", checkedAt).put("time_zone", "Asia/Shanghai")
        .put("refresh", freshness(true)).put("capabilities", JSONArray().put("sync"))

    private fun freshness(valid: Boolean) = JSONObject().put("status", "no_run")
        .put("valid_snapshot_at", if (valid) checkedAt else JSONObject.NULL)

    private fun lecture(id: String) = JSONObject().put("lecture_id", id).put("revision", 1)
        .put("verification", "verified").put("timezone", "Asia/Shanghai").put("title", "fixture")
        .put("activity_date", "2026-12-17").put("documents", JSONArray().put(JSONObject().put("sha256", "fixture")))

    private fun window(row: JSONObject) = JSONObject().put("items", JSONArray().put(row))
        .put("has_more", false).put("next_cursor", JSONObject.NULL).put("server_time", checkedAt)
        .put("from", "2026-12-14").put("to_exclusive", "2026-12-21")
        .put("time_zone", "Asia/Shanghai").put("refresh", freshness(true))

    private fun syncPage(row: JSONObject?, snapshot: String, cursor: String, valid: Boolean = true): JSONObject {
        val items = JSONArray()
        if (row != null) items.put(JSONObject().put("kind", "lecture").put("sequence", 1).put("lecture", row))
        return JSONObject().put("items", items).put("snapshot_id", snapshot).put("sync_cursor", cursor)
            .put("next_cursor", JSONObject.NULL).put("has_more", false).put("server_time", checkedAt)
            .put("refresh", freshness(valid))
    }

    private fun file(id: String, version: Int, name: String, mime: String, bytes: ByteArray) =
        JSONObject().put("kind", "file").put("file_id", id).put("version", version).put("sha256", sha(bytes))
            .put("size_bytes", bytes.size).put("filename", name).put("media_type", mime)
            .put("content_path", "/api/v1/files/$id/content?version=$version")

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).radarHex()

    private fun expectIo(work: () -> Unit) {
        try {
            work()
            error("expected IO refusal")
        } catch (_: IOException) {
        }
    }

    private fun wire(data: JSONObject, status: Int = 200) =
        Reply(status, data.toString().toByteArray(), mapOf("Content-Type" to "application/json"))

    private data class Reply(val code: Int, val body: ByteArray, val headers: Map<String, String>)

    private class FakeHttps(url: URL, reply: (FakeHttps) -> Reply) : HttpsURLConnection(url) {
        private val response by lazy { reply(this) }
        private val sent = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode(): Int = response.code
        override fun getHeaderField(name: String): String? = response.headers[name]
        override fun getContentLengthLong(): Long = response.headers["Content-Length"]?.toLong() ?: -1
        override fun getContentType(): String? = response.headers["Content-Type"]
        override fun getInputStream(): InputStream = response.body.inputStream()
        override fun getErrorStream(): InputStream = response.body.inputStream()
        override fun getOutputStream(): OutputStream = sent
        override fun getCipherSuite(): String = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
}
