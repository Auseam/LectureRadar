package io.github.auseam.lectureradar

import io.github.auseam.lectureradar.calendar.CalendarResult as RadarCalendarResult

import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.*
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

private data class LectureBatch(
    val page: JSONObject?, val source: String, val problem: Throwable?, val mapped: Set<String>,
    val notes: Map<String, Highlight> = emptyMap(), val consumed: Int = 0,
    val pool: List<JSONObject>? = null
)
private class CataloguePage(val container:LinearLayout,var revision:Int=0,var snapshotAt:String="") {
    var feedbackVersion = 0
    var current: LectureBatch? = null
    var anchor: String? = null
}
private const val DISCOVERY_DETAIL = "interest_discovery"
internal fun windowRange(window:String,today:LocalDate):Pair<LocalDate,LocalDate>{
    val monday=today.minusDays((today.dayOfWeek.value-1).toLong())
    return when(window){"current_week"->monday to monday.plusWeeks(1);"next_week"->monday.plusWeeks(1) to monday.plusWeeks(2);else->today to today.plusDays(30)}
}
private val shanghai = ZoneId.of("Asia/Shanghai")
internal fun sameSnapshot(first: JSONObject?, next: JSONObject?): Boolean {
    fun stamp(meta: JSONObject?) = meta?.str("valid_snapshot_at").orEmpty().ifBlank { meta?.str("last_success_at").orEmpty() }
    val version = stamp(first)
    return version.isNotBlank() && version == stamp(next)
}

private fun MainActivity.learnMapped(rows: List<JSONObject>, scope: String?, owner: Int): Set<String> {
    if (scope == null || scope != sessionScope || scope != store.activeCacheScope() || owner != epoch) return emptySet()
    val journal = calendar
    val book = PreferenceBook(applicationContext, scope)
    val mapped = mutableSetOf<String>()
    val legacy = runCatching { upgradeSnapshot?.get() }.getOrNull()?.takeIf { it.first == scope }?.second.orEmpty()
    val tracked = runCatching { journal.trackedIds().toSet() }.getOrDefault(emptySet())
    for (row in rows) {
        if (epoch != owner || journal !== calendar || scope != store.activeCacheScope()) throw InterruptedException()
        val id = row.str("lecture_id")
        if (id in tracked && runCatching { journal.confirmed(id) }.getOrDefault(false)) {
            mapped.add(id)
            if (id in legacy && row.canRate()) book.mark(row, Signal.GOING)
        }
    }
    return mapped
}

// The pending endpoint is auxiliary. A partial response cannot overwrite a
// complete conflict set, nor can it be appended to pages from an older run.
private fun MainActivity.recommendationConflicts(rows: List<JSONObject>, live: Boolean, owner: Int, scope: String,
                                                  staged: MutableMap<String,JSONObject>): Set<String> {
    if (rows.isEmpty()) return emptySet()
    val key = "recommendation:conflicts"
    fun signature(row: JSONObject) = listOf("activity_date","start_time").joinToString("|") { row.str(it) }
    fun cached(): Set<String> {
        val veto = store.cached(key) ?: return emptySet()
        return rows.mapNotNull { row -> row.str("lecture_id").takeIf { veto.str(it) == signature(row) } }.toSet()
    }
    if (!live) return cached()
    val seen = mutableSetOf<String>()
    val conflicts = mutableSetOf<String>()
    var cursor: String? = null
    while (true) {
        if (epoch != owner || store.activeCacheScope() != scope || Thread.currentThread().isInterrupted) throw InterruptedException()
        if (seen.size >= 100 || !seen.add(cursor.orEmpty())) return cached()
        val result = try { api.pendingPart(cursor, scope) }
            catch (e: InterruptedException) { throw e }
            catch (_: Exception) { return cached() }
        conflicts.addAll(conflictingTimes(rows, result.objects("items")))
        if (!result.optBoolean("has_more")) break
        cursor = result.str("next_cursor").takeIf { it.isNotBlank() } ?: return cached()
    }
    val veto = JSONObject()
    for (row in rows) {
        val id = row.str("lecture_id")
        if (id in conflicts) veto.put(id, signature(row))
    }
    staged[key] = veto
    return conflicts
}

private fun MainActivity.rankBatch(batch: LectureBatch, scope: String): LectureBatch {
    val feedback = PreferenceBook(applicationContext, scope).entries()
    val picks = interestPicks(batch.pool.orEmpty(), java.time.LocalDateTime.now(shanghai), LearnedInterests(feedback))
    val data = JSONObject().put("items", org.json.JSONArray(picks.map { it.first }))
        .put("refresh", batch.page?.optJSONObject("refresh"))
    return batch.copy(page = data, notes = picks.associate { it.first.str("lecture_id") to it.second })
}

// Read one source to completion before sorting. Never append pages from a
// different cache/connection over a partially downloaded online result.
private fun MainActivity.completeBatch(window: String, offline: Boolean, owner: Int): LectureBatch {
    val today = LocalDate.now(shanghai)
    val query = if (window == INTERESTS) "future_30d" else "current_week"
    val range = windowRange(query, today)
    val scope = store.activeCacheScope() ?: throw InterruptedException()
    fun collect(source: String, failure: Throwable?): LectureBatch {
        val staged = linkedMapOf<String,JSONObject>()
        // The normal 30-day tab can cache just its first page. Keep the
        // complete recommendation snapshot independent from that tab.
        val standard = "lectures:$query:"
        val full = if (window == INTERESTS) "recommendations:future_30d:" else standard
        val prefix = if (source=="cache" && full != standard &&
            store.cached(full)?.str("from") != range.first.toString()) standard else full
        fun publish() {
            if (epoch!=owner || scope != store.activeCacheScope() || Thread.currentThread().isInterrupted) throw InterruptedException()
            if (staged.isNotEmpty()) store.putPages(scope, staged)
        }
        val all = mutableListOf<JSONObject>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        var meta: JSONObject? = null
        val sync = if (source=="local") store.syncCursor(scope) else null
        do {
            if (epoch!=owner || scope != store.activeCacheScope() || Thread.currentThread().isInterrupted) throw InterruptedException()
            val part = when (source) {
                "live" -> api.windowPart(query, cursor, scope).also { staged[prefix+cursor.orEmpty()]=it }
                "local" -> store.localLectures(query, offset=all.size, limit=100)
                else -> store.cached(prefix+cursor.orEmpty())
            } ?: throw java.io.IOException("此页未缓存")
            if (part.str("from") != range.first.toString() || part.str("to_exclusive") != range.second.toString())
                throw java.io.IOException("日期窗口已变化")
            val pageMeta=part.optJSONObject("refresh")
            if(cursor==null) meta=pageMeta
            else if(source!="local" && !sameSnapshot(meta,pageMeta)) throw java.io.IOException("讲座已更新，请重新读取")
            val items = part.objects("items")
            all.addAll(items)
            if (!part.optBoolean("has_more")) break
            cursor = if (source == "local") all.size.toString() else part.str("next_cursor")
            if (items.isEmpty() || cursor.isBlank() || !seen.add(cursor) || seen.size > 100)
                throw java.io.IOException("清单分页异常")
        } while (true)
        if (source=="local" && sync!=store.syncCursor(scope)) throw java.io.IOException("本机清单已更新")
        if (window == "current_week") {
            publish()
            val rows = currentWeekRows(all, today)
            val data = JSONObject().put("items", org.json.JSONArray(rows)).put("refresh", meta)
            return LectureBatch(data, source, failure, learnMapped(rows, scope, owner))
        }
        val blocked = recommendationConflicts(all, source == "live", owner, scope, staged)
        publish()
        val eligible = datedRows(all, range).filterNot { it.str("lecture_id") in blocked }
        val mapped = learnMapped(eligible, scope, owner)
        val initial = LectureBatch(JSONObject().put("refresh",meta),source,failure,mapped,pool=eligible)
        return rankBatch(initial, scope)
    }
    var error: Exception? = null
    if (!offline) try { return collect("live", null) }
    catch (e: InterruptedException) { throw e }
    catch (e: Exception) { error = e }
    if (store.syncCursor(scope) != null) {
        try { return collect("local", error) }
        catch (e: java.io.IOException) { return collect("local", error) }
    }
    return try { collect("cache", error) }
    catch (e: java.io.IOException) { LectureBatch(null,"cache",error,emptySet()) }
}

private fun MainActivity.readBatch(owner:Int, selectedWindow:String, history:Boolean,cursor:String?,offset:Int,mode:String): LectureBatch {
    val scope=store.activeCacheScope()
    val sourceWindow=if(history) "history" else selectedWindow
    val offline = mode in setOf("local","cache","startup")
    if (sourceWindow == INTERESTS || sourceWindow == "current_week") return completeBatch(sourceWindow,offline,owner)
    var error:Throwable?=null
    val online=if(offline)null else try { if(history) api.history(historyQuery,cursor) else api.lectures(sourceWindow,cursor) } catch(t:Exception){error=t;null}
    val cacheKey=(if(history)"history:$historyQuery:" else "lectures:$sourceWindow:")+cursor.orEmpty()
    val range=windowRange(sourceWindow,LocalDate.now(shanghai))
    val cached=if(online==null && mode!="local")store.cached(cacheKey)?.takeIf {
        history || (it.str("from")==range.first.toString() && it.str("to_exclusive")==range.second.toString())
    } else null
    val local=if(online==null && cursor==null && mode in setOf("local","startup","auto"))store.localLectures(sourceWindow,if(history)historyQuery else "",offset,40) else null
    val hasLocalSnapshot=store.activeCacheScope()?.let{store.syncCursor(it)}!=null
    val useLocal=local!=null && (mode=="local" || hasLocalSnapshot || local.objects("items").isNotEmpty())
    val result=online ?: if(useLocal)local else cached
    val raw = result?.objects("items").orEmpty()
    val rows = if(history)raw else datedRows(raw, range)
    if(rows.size != raw.size) result?.put("items",org.json.JSONArray(rows))
    val mapped = learnMapped(rows, scope, owner)
    return LectureBatch(result,when{online!=null->"live";useLocal->"local";else->"cache"},error,mapped,consumed=raw.size)
}

private fun MainActivity.windowChoices(): LinearLayout {
    val options = listOf("current_week" to "本周","next_week" to "下周","future_30d" to "未来30天",INTERESTS to "我可能感兴趣的")
    val chips = options.map { (value,title) ->
        val active = window == value
        action(title,active) { if (window!=value) { window=value; showPage() } }.apply {
            pad(4,6)
            minWidth=dp(48)
            background=touch(if(active)R.color.accent else R.color.card,7)
            isSelected=active
        }
    }
    val widths = chips.map { maxOf(dp(48), kotlin.math.ceil(it.paint.measureText(it.text.toString())).toInt()+dp(12)) }
    val compact = widths.sum()+dp(44) > dp(resources.configuration.screenWidthDp)
    return column().apply {
        background=shape(R.color.card,10,true)
        pad(3)
        for(indices in chips.indices.toList().chunked(if(compact) 2 else 4)) {
            if(childCount>0)space(2)
            val group=line()
            indices.forEachIndexed { pos,index ->
                if(pos>0)group.gap(2)
                group.addView(chips[index],LinearLayout.LayoutParams(if(compact)0 else widths[index],-2,1f))
            }
            addView(group)
        }
    }
}

internal fun MainActivity.lectureScreen(){
    body.addView(windowChoices());body.space(9)
    val today=LocalDate.now(shanghai)
    catalogueDay=today
    val (start,limit)=windowRange(window,today)
    val end=limit.minusDays(1)
    val dates = label("${start.monthValue}月${start.dayOfMonth}日 — ${end.monthValue}月${end.dayOfMonth}日 · 北京时间",14f,R.color.muted)
    if (window == INTERESTS) {
        body.addView(line().apply {
            flex(dates)
            gap(6)
            addView(textAction("我的偏好") { open(Page("preferences")) }.apply {
                setTextColor(getColor(R.color.accent))
            })
        })
    } else body.addView(dates)
    if(setupNeeded())return
    val content=column();body.addView(content)
    attachCatalogue(content,false)
    if(window!=INTERESTS){
        body.space(16)
        body.addView(textAction("查看全部待核验线索"){open(Page("pending"))})
    }
    body.space(16);selectedBar()
}
internal fun MainActivity.pendingScreen(){
    if(setupNeeded())return
    val pendingBox=column()
    body.addView(pendingBox)
    loadPending(pendingBox)
}

internal fun MainActivity.historyScreen(){
    body.addView(searchLine("搜索题目、机构或主讲人",historyQuery){q->historyQuery=q;showPage()})
    if(setupNeeded())return
    val content=column();body.addView(content);attachCatalogue(content,true)
}
private fun MainActivity.attachCatalogue(container:LinearLayout,history:Boolean){
    val catalogue=CataloguePage(container)
    reloadCatalogue={loadLectures(catalogue,history,replace=true)}
    markCatalogueOffline={
        if(container.childCount==0) {
            catalogue.revision++
            loadLectures(catalogue,history,mode="startup")
        } else status("本机缓存"+catalogue.snapshotAt.takeIf{it.isNotEmpty()}?.let{" · "+prettyTime(it)}.orEmpty(),true)
    }
    loadLectures(catalogue,history,mode=if(cacheFirstOnOpen)"startup" else "auto")
}
private fun MainActivity.loadLectures(catalogue:CataloguePage,history:Boolean,cursor:String?=null,offset:Int=0,mode:String="auto",replace:Boolean=false,
    rerank:LectureBatch?=null,anchor:String?=null){
    val container=catalogue.container
    val revision=catalogue.revision
    val feedbackVersion=catalogue.feedbackVersion
    if(!replace && cursor==null && offset==0){status("正在读取…")}
    val selectedWindow=window
    val owner=epoch
    val scope=sessionScope
    task({
        if (rerank != null && scope != null) rankBatch(rerank,scope)
        else readBatch(owner,selectedWindow,history,cursor,offset,mode)
    }, {batch->
        if(revision!=catalogue.revision)return@task
        if(rerank != null && feedbackVersion != catalogue.feedbackVersion) return@task
        val result=batch.page
        val refresh = result?.optJSONObject("refresh") ?: healthInfo?.optJSONObject("refresh") ?: store.cached("health")?.optJSONObject("refresh")
        val latest=refresh?.str("valid_snapshot_at").orEmpty().ifEmpty{refresh?.str("last_success_at").orEmpty()}
        if(latest.isNotEmpty())catalogue.snapshotAt=latest
        val refreshState=refresh?.str("status").orEmpty()
        val noValidSnapshot=refreshState=="no_run" && latest.isEmpty()
        if(batch.problem!=null || batch.source!="live")status((batch.problem?.let{errorLabel(it)+" · "}.orEmpty())+"本机缓存"+
                if(latest.isNotEmpty())" · "+prettyTime(latest) else "",true)
        else {
            val message=when(refreshState){"failed"->"最近采集失败";"partial"->"部分来源未完成";"queued"->"采集已排队";"running"->"正在采集";else->if(noValidSnapshot)"尚无有效采集快照" else "已连接工作站"}
            status(message+if(latest.isNotEmpty())" · 有效快照 "+prettyTime(latest) else "",refreshState in listOf("failed","partial") || noValidSnapshot)
        }
        val previousTop = anchor?.let { container.findViewWithTag<android.view.View>(it)?.top }
        if(replace){
            if(rerank==null && batch.source!="live" && container.childCount>0)return@task
            // A vote must not invalidate a newer in-flight online snapshot.
            if (rerank == null) catalogue.revision++
        }
        if (batch.pool != null && rerank == null) {
            catalogue.current = batch
            if (feedbackVersion != catalogue.feedbackVersion) {
                loadLectures(catalogue,false,replace=true,rerank=batch,anchor=catalogue.anchor)
                return@task
            }
        }
        if (replace) container.removeAllViews()
        val rows=result?.objects("items").orEmpty()
        if(!history && selectedWindow==INTERESTS){
            val firstStart=rows.firstOrNull { it.str("start_time").isNotEmpty() }
            scheduleBoundary(firstStart?.let { runCatching { java.time.LocalDateTime.parse(it.str("activity_date")+"T"+it.str("start_time")) }.getOrNull() })
        }
        if(result==null && cursor!=null){
            val retry=action("此页未缓存，重新连接后再试"){}
            retry.setOnClickListener{container.removeView(retry);loadLectures(catalogue,history,cursor,offset,"live")}
            container.addView(retry);return@task
        }
        added.removeAll(rows.map{it.str("lecture_id")}.toSet());added.addAll(batch.mapped)
        if(rows.isEmpty() && cursor==null && offset==0 && result?.optBoolean("has_more")!=true){
            container.space(30)
            container.addView(label(when{
                (batch.problem!=null || mode=="startup") && result==null -> "本机暂无这段内容的缓存"
                !history && selectedWindow==INTERESTS && !noValidSnapshot -> if(refreshState in listOf("partial","failed")) "已核讲座中暂无匹配，部分来源尚未完成" else "未来 30 天暂无匹配的已核讲座"
                noValidSnapshot -> "工作站尚无可展示的有效清单"
                refreshState in listOf("partial","failed") -> "此窗口尚无可确认的条目"
                history && historyQuery.isNotBlank() -> "未找到匹配的历史讲座"
                else -> if(history)"暂无历史讲座" else "此窗口暂无已核讲座"
            },17f,R.color.muted));return@task
        }
        val today = LocalDate.now(shanghai)
        if (!history && catalogueDay != today) { showPage(); return@task }
        val current = !history && selectedWindow == "current_week"
        val firstPast = if (current) rows.indexOfFirst { LocalDate.parse(it.str("activity_date")) < today } else -1
        var last=""
        for((index,row) in rows.withIndex()){
            val day=row.str("activity_date")
            if(day!=last){
                if (index == firstPast) {
                    if (index == 0) {
                        container.space(18)
                        container.addView(label("本周接下来暂无已核讲座",17f,R.color.ink,true))
                    }
                    container.space(22)
                    container.divider()
                    container.space(6)
                    container.addView(section("本周早些时候").apply { markHeading() })
                }
                container.space(if(index == firstPast) 3 else if(last.isEmpty())12 else 18)
                val heading=line()
                val isToday = !history && day == today.toString()
                val earlier = firstPast >= 0 && index >= firstPast
                val caption = if (isToday) "今天 · " + chineseDate(day) else chineseDate(day)
                val ink = when { isToday -> R.color.accent; earlier -> R.color.muted; else -> R.color.ink }
                heading.addView(label(caption,if (earlier) 16f else 18f,ink,true).apply{markHeading()})
                heading.gap(12)
                heading.addView(android.view.View(this).apply{setBackgroundColor(getColor(R.color.border))},LinearLayout.LayoutParams(0,dp(1),1f))
                container.addView(heading);container.space(7);last=day
            }
            val id = row.str("lecture_id")
            lectureCard(container,row,!history,batch.notes[id]) {
                if (batch.pool != null && epoch == owner) {
                    // Invalidate any older rerank before reading the saved choice.
                    catalogue.feedbackVersion++
                    catalogue.anchor = id
                    loadLectures(catalogue,false,replace=true,rerank=catalogue.current ?: batch,anchor=id)
                }
            }
        }
        if (previousTop != null) {
            val expected = catalogue.revision
            androidx.core.view.OneShotPreDrawListener.add(container) {
                if (owner == epoch && expected == catalogue.revision) {
                    val next = container.findViewWithTag<android.view.View>(anchor)
                    if (next != null) scroll.scrollBy(0,next.top - previousTop)
                }
            }
        }
        if(result?.optBoolean("has_more")==true){
            val next=result.str("next_cursor")
            val button=action("加载更多"){ }
            button.setOnClickListener{
                container.removeView(button)
                loadLectures(catalogue,history,next.takeIf{batch.source!="local" && it.isNotBlank()},offset+batch.consumed,batch.source)
            }
            container.addView(button)
        }
    })
}
private fun venueLabel(row: JSONObject) = row.str("location").ifBlank {
    if (row.str("participation")=="registration_required" && row.str("announcement_summary").contains("地点报名后另行通知"))
        "报名后通知地点" else "地点待定"
}
private fun MainActivity.highlight(note: Highlight): LinearLayout = column().apply {
    background=shape(R.color.wash,8)
    pad(11,9)
    addView(label(note.heading,14f,R.color.accent,true))
    space(2)
    addView(label(note.why,15f,R.color.ink))
}

private fun MainActivity.lectureCard(container:LinearLayout,row:JSONObject, selectable:Boolean, note:Highlight?=null, changed:()->Unit = {}){
    val id=row.str("lecture_id")
    val group=column().apply {
        tag=id
        background=shape(R.color.card,10,true);pad(1);clipToOutline=true
    }
    val canSelect=selectable && row.str("verification")=="verified" && row.str("event_status")!="cancelled"
    val main=column().apply{
        background=touch(R.color.card,9);pad(13,10);isFocusable=true;minimumHeight=dp(48)
        contentDescription=listOf("查看讲座详情",row.str("title"),row.str("start_time").ifEmpty{"时间待定"},row.str("institution"),venueLabel(row)).filter{it.isNotBlank()}.joinToString("，")
    }
    val start=row.str("start_time").ifBlank{"时间待定"};val end=row.str("end_time")
    val state=when(row.str("event_status")){"cancelled"->" · 已取消";"rescheduled"->" · 已改期";else->""}
    val time=label(start+(if(end.isEmpty())"" else "–$end")+state,16f,R.color.ink,true).apply {
        fontFeatureSettings="tnum"

    }
    main.addView(time);main.space(4)
    main.addView(label(row.str("title"),19f,R.color.ink,true))
    main.space(5)
    main.addView(label(listOf(row.str("institution"),venueLabel(row)).filter{it.isNotBlank()}.joinToString("  ·  "),14f,R.color.muted))
    var noteView: LinearLayout? = null
    val description = main.contentDescription
    if(note!=null){
        main.space(9)
        val entry = when(row.str("participation")){
            "registration_required" -> "需报名"
            "restricted" -> "限指定人群"
            else -> ""
        }
        if(entry.isNotBlank()){
            main.addView(label(entry,14f,R.color.warning,true))
            main.space(5)
        }
        noteView = highlight(note)
        main.addView(noteView)
        main.contentDescription = listOf(main.contentDescription, note.heading, note.why, entry).filter { it.isNotBlank() }.joinToString("，")
    }
    if (id in added && !row.canRate()) main.addView(label("已关联日历",13f,R.color.accent))
    main.setOnClickListener{
        if (page.name=="pending") {
            viewed["pending:"+id]=row
            open(Page("pendingDetail",id))
        } else {
            viewed[id]=row
            val origin = when { note == null -> ""; note.discovery -> DISCOVERY_DETAIL; else -> INTERESTS }
            open(Page("detail",id,origin))
        }
    }
    group.addView(main)
    val fullDescription = main.contentDescription
    feedbackRow(row, detail=false, canSelect=canSelect) {
        if (note?.fromChoice == true) {
            val active = sessionScope?.let { PreferenceBook(this, it).read(id)?.positive } == true
            noteView?.visibility = if (active) android.view.View.VISIBLE else android.view.View.GONE
            main.contentDescription = if (active) fullDescription else description
        }
        changed()
    }?.let {
        group.divider()
        group.addView(it)
    }
    container.addView(group);container.space(6)
}
internal fun MainActivity.selectedBar(){
    actionBar.removeAllViews();actionBar.visibility=if(selected.isEmpty())android.view.View.GONE else android.view.View.VISIBLE
    if(selected.isNotEmpty())actionBar.addView(action("将已选的 ${selected.size} 场加入日历",true){beginCalendarAdd(selected.values.toList())})
}
private fun MainActivity.loadPending(container:LinearLayout,cursor:String?=null){
    task({
        val response=runCatching{api.pending(cursor)}; val value=response.getOrNull() ?: store.cached("pending:"+cursor.orEmpty())
        value to response.isFailure
    },{(page,offline)->
        container.space(14); if(offline)container.addView(label("待核验区域显示本地缓存",14f,R.color.muted))
        val rows=page?.objects("items").orEmpty()
        rows.forEach { row ->
            val date = row.str("activity_date")
            container.space(8)
            container.addView(label(if(date.isBlank()) "活动日期待核" else chineseDate(date), 15f, R.color.muted, true))
            container.space(5)
            lectureCard(container,readOnlyLead(row),false)
        }
        if(rows.isEmpty())container.addView(label(if(offline)"本机暂无待核验缓存" else "暂无待核验讲座",15f,R.color.muted))
        val next=page?.str("next_cursor").orEmpty()
        if(next.isNotBlank()){val more=action("更多待核验讲座"){};more.setOnClickListener{container.removeView(more);loadPending(container,next)};container.addView(more)}
    })
}
internal fun readOnlyLead(row: JSONObject): JSONObject =
    JSONObject(row.toString()).put("verification","pending").put("event_status","pending")

internal fun MainActivity.pendingDetailScreen(){
    val lead=viewed["pending:"+page.id]
    if(lead==null){
        status("请重新选择待核验线索",true)
        body.addView(action("查看全部待核验线索"){switch(Page("pending"))})
        return
    }
    renderDetail(lead)
    status("待核验 · 仅供查看",true)
}
internal fun MainActivity.detailScreen(){
    val id=page.id
    val seed=viewed[id]
    if(seed!=null)renderDetail(seed) else status("正在读取详情…")
    if(seed?.str("verification")=="pending"){status("待核验 · 仅供查看",true);return}
    val originCalendar=calendar
    task({val r=runCatching{api.lecture(id)}
        val calendarStatus=Triple(originCalendar.confirmed(id),originCalendar.lastOutcome(id),originCalendar.pendingHandoff(id))
        Triple(r.getOrNull() ?: store.knownLecture(id) ?: store.cached("lecture:$id") ?: seed,r.exceptionOrNull(),calendarStatus)
    }, { (row,error,calendarStatus)->
        if(calendarStatus.first)added.add(id) else added.remove(id)
        if(row!=null){
            viewed[id]=row
            renderDetail(row)
        }
        if(calendarStatus.third){
            body.addView(detailLine("系统日历","已交给系统，保存结果待核"))
            body.addView(action("已核对系统日历中没有该日程"){confirm("重新允许加入日历？","确认系统日历中没有该日程后，可以再次加入。","确认未保存"){
                task({originCalendar.acknowledgeAbsent(id)},{showPage()})
            }})
        } else if(calendarStatus.second !in listOf(null,RadarCalendarResult.NoChange)){
            body.addView(detailLine("日历同步",calendarStatus.second!!.text))
        }
        if(error!=null)status(errorLabel(error)+(if(row!=null)" · 缓存详情" else ""),true) else status("")
    })
}
private fun MainActivity.renderDetail(row:JSONObject){
    body.removeAllViews()
    val id=row.str("lecture_id")
    body.addView(label(row.str("institution"),15f,R.color.muted,true));body.space(6)
    body.addView(label(row.str("title"),25f,R.color.ink,true).apply{markHeading()});body.space(18)
    val reason = column()
    var request = 0
    fun updateReason() {
        if (page.name != "detail" || page.title !in setOf(INTERESTS,DISCOVERY_DETAIL) || !row.canRate()) return
        val scope = sessionScope ?: return
        val revision = ++request
        reason.removeAllViews()
        task({
            val model = LearnedInterests(PreferenceBook(applicationContext, scope).entries())
            interestPicks(listOf(row), java.time.LocalDateTime.now(shanghai), model).firstOrNull()?.second
        }, { note ->
            if (request == revision && note != null) {
                // Re-scoring a single item cannot decide which slot it
                // occupied in the full list.
                reason.addView(highlight(note.copy(discovery=note.discovery && page.title==DISCOVERY_DETAIL)))
                reason.space(14)
            }
        })
    }
    body.addView(reason)
    updateReason()
    if(page.name=="detail") feedbackRow(row, detail=true, canSelect=false, changed=::updateReason)?.let {
        body.addView(it)
        body.space(12)
    }
    body.divider();body.space(12)
    val time=row.str("start_time").ifBlank{"时间待定"} + row.str("end_time").let{if(it.isEmpty()) " · 结束时间待定" else "–$it"}
    body.addView(detailLine("时间",chineseDate(row.str("activity_date"))+"  "+time))
    body.addView(detailLine("地点",venueLabel(row)))
    body.addView(detailLine("主讲人",row.str("speaker").ifBlank{"原公告未提供"}))
    listOf("speaker_biography" to "主讲人简介","announcement_summary" to "讲座内容","registration_deadline_text" to "报名截止").forEach{(key,title)->
        val text=row.str(key);if(text.isNotEmpty())body.addView(detailLine(title,text))
    }
    val participation=when(row.str("participation")){"public"->"公开";"restricted"->"限校内或指定群体";"registration_required"->"需报名";else->"原公告未明确"}
    body.addView(detailLine("参与条件",participation))
    val statusLabel=when(row.str("event_status")){"announced"->"已公告";"rescheduled"->"已核验改期";"cancelled"->"已核验取消";else->"待核验"}
    body.addView(detailLine("状态",statusLabel));val reasons=row.optJSONArray("reasons");if(row.str("verification")!="verified" && reasons!=null)body.addView(detailLine("待核原因",(0 until reasons.length()).map{reasonLabel(reasons.optString(it))}.distinct().joinToString("、")))
    val url=row.str("source_url");if(url.startsWith("https://")){
        val links=line();links.flex(action("打开原公告",true){browseUrl(url)});links.gap(8);links.flex(action("复制原文链接"){copy(url);toast("已复制原文链接")});body.addView(links)
    }
    val duplicates=row.optJSONArray("duplicate_sources");if(duplicates!=null)for(i in 0 until duplicates.length()){
        val extra=duplicates.optString(i);body.space(6);body.addView(action("查看转载公告"){browseUrl(extra)})
    }
    val registration=row.str("registration_url");if(row.str("verification")=="verified" && registration.isNotEmpty()){body.space(6);body.addView(action("打开报名链接"){browseUrl(registration)})}
    row.objects("documents").filter{it.str("url") in row.optJSONArray("images").let{a->if(a==null)emptyList() else (0 until a.length()).map(a::optString)}}.forEach{doc->
        body.space(6);body.addView(action("查看原始海报"){openPoster(doc)})
    }
    body.space(10)
    if(row.str("verification")=="verified"){
        body.addView(action("查看修订记录"){open(Page("revisions",id))});body.space(6)
        body.addView(action("关联资料"){open(Page("files",title="关联资料",id="@lecture:$id"))});body.space(6)
        if(row.str("event_status")!="cancelled")body.addView(action(if(id in added)"核对日历关联" else "加入日历"){beginCalendarAdd(listOf(row))})
    }
    row.str("last_verified_at").takeIf{it.isNotEmpty()}?.let{body.space(14);body.addView(label("最近核验 "+prettyTime(it),13f,R.color.muted))}
    body.space(20)
}
internal fun MainActivity.searchLine(hint:String,value:String,submit:(String)->Unit):LinearLayout = line().apply{
    val input=EditText(this@searchLine).apply{
        this.hint=hint;setText(value);setSingleLine();textSize=16f
        inputType=InputType.TYPE_CLASS_TEXT;imeOptions=EditorInfo.IME_ACTION_SEARCH
        styleField()
        setOnEditorActionListener{_,id,_->if(id==EditorInfo.IME_ACTION_SEARCH){submit(text.toString().trim());true}else false}
    }
    flex(input);gap(4);addView(icon(R.drawable.ic_search,"搜索"){submit(input.text.toString().trim())},dp(48),dp(48))
}

private fun reasonLabel(reason:String):String=when{
    reason=="wechat_channel_not_verified"->"需要核验微信原文"
    reason=="activity_date_missing"->"公告日期仍待确认"
    reason=="detail_unverified"->"未取得可核验的公告正文"
    reason.contains("venue") || reason.contains("location")->"地点或园区待核"
    reason.contains("speaker")->"不同来源的讲者信息待核"
    reason.contains("poster")->"海报及正文待核"
    reason.contains("schedule_change")->"原公告有变更线索"
    reason.contains("duplicate")->"可能是同一场讲座的转载"
    reason.contains("time") || reason.contains("date") || reason.contains("session")->"场次或时间存在歧义"
    else->"来源信息仍待复核"
}
