package io.github.auseam.lectureradar

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.*
import io.github.auseam.lectureradar.calendar.CalendarIntegration
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal data class Page(val name: String, val id: String = "", val title: String = "")
class MainActivity : Activity() {
    internal lateinit var store: RadarStore
    internal lateinit var api: RadarApi
    internal lateinit var calendar: CalendarIntegration
    internal var sessionScope:String?=null
    internal lateinit var body: LinearLayout
    internal lateinit var actionBar: LinearLayout
    internal lateinit var scroll: ScrollView
    internal val io = Executors.newFixedThreadPool(3)
    internal var page = Page("lectures")
    internal var window = "next_week"
    internal val selected = linkedMapOf<String,JSONObject>()
    internal val added = mutableSetOf<String>()
    internal val viewed = mutableMapOf<String,JSONObject>()
    internal var upgradeSnapshot: Future<Pair<String?, Set<String>>>? = null
    @Volatile internal var epoch = 0
    internal var catalogueDay: java.time.LocalDate? = null
    private val boundary = Runnable {
        if (inForeground && page.name == "lectures" && !isDestroyed && !isFinishing) showPage()
    }
    private fun windowForAction(value: String?) = when(value) {
        "io.github.auseam.lectureradar.NEXT_WEEK" -> "next_week"
        "io.github.auseam.lectureradar.CURRENT_WEEK" -> "current_week"
        "io.github.auseam.lectureradar.INTERESTS" -> INTERESTS
        else -> null
    }
    internal fun scheduleBoundary(at: java.time.LocalDateTime? = null) {
        if (!inForeground || page.name != "lectures") return
        val now = java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))
        val midnight = now.toLocalDate().plusDays(1).atStartOfDay()
        val next = if(at!=null && at < midnight) at else midnight
        root.removeCallbacks(boundary)
        root.postDelayed(boundary, java.time.Duration.between(now,next).toMillis().coerceAtLeast(0L)+100L)
    }
    internal var historyQuery = ""
    internal var fileQuery = ""
    internal var healthInfo: JSONObject? = null
    internal var permissionAction: (() -> Unit)? = null
    internal var incomingShare: Intent? = null
    internal var importId = java.util.UUID.randomUUID().toString()
    internal val stack = ArrayDeque<Page>()
    private var status: TextView? = null
    private lateinit var root: LinearLayout
    internal var calendarSession = false
    internal var firstSetup = false
    internal var cacheFirstOnOpen=false
        private set
    internal var reloadCatalogue:(()->Unit)?=null
    internal var markCatalogueOffline:(()->Unit)?=null
    internal var retryConnectionButton:TextView?=null
    private var startupNotice:TextView?=null
    private var startupMessage=""
    private var startupFailed=false
    private var inForeground=false
    private var wasStopped=false
    @Volatile private var connectionGeneration=0L
    private var connectionTask:Future<*>?=null
    private var lastStartAt=-10_000L
    internal var checkConnection:(String,()->Boolean)->StartupResult={address,active->
        StartupConnection(applicationContext).connect(address,active)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if(android.os.Build.VERSION.SDK_INT>=27){
            val appWindow=getWindow()
            appWindow.navigationBarColor=getColor(R.color.card)
            val night=resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
            androidx.core.view.WindowInsetsControllerCompat(appWindow,appWindow.decorView).isAppearanceLightNavigationBars=
                night!=android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        store = RadarStore(this); api = RadarApi(store);bindSession()
        val original = sessionScope
        val journal = calendar
        upgradeSnapshot = io.submit<Pair<String?, Set<String>>> {
            val ids = LegacySignals(applicationContext).snapshot(original) {
                journal.trackedIds().filter { journal.confirmed(it) }.toSet()
            }
            if (original != null) for (id in ids) {
                if (original != store.activeCacheScope()) break
                val stored = runCatching { store.knownLecture(id) }.getOrNull()
                if (stored != null && original == store.activeCacheScope())
                    PreferenceBook(applicationContext, original).mark(stored, Signal.GOING)
            }
            original to ids
        }
        importId=state?.getString("importId") ?: importId
        window = state?.getString("window") ?: windowForAction(intent.action) ?: "next_week"
        page = Page(state?.getString("page") ?: "lectures", state?.getString("id").orEmpty(), state?.getString("title").orEmpty())
        historyQuery = state?.getString("history").orEmpty(); fileQuery = state?.getString("files").orEmpty()
        val restored = state?.takeIf{it.getString("selectionScope")==sessionScope}?.getStringArrayList("selected") ?: arrayListOf()
        restored.forEach { value -> runCatching { JSONObject(value) }.getOrNull()?.let { selected[it.str("lecture_id")] = it } }
        incomingShare = intent.takeIf { it.action == Intent.ACTION_SEND }
        if (incomingShare != null) page = Page("import")
        firstSetup=state?.getBoolean("firstSetup") ?: !store.connectionConfigured()
        if(firstSetup && !store.connectionConfigured())page=Page("settings")
        cacheFirstOnOpen=StartupConnection.supports(startupAddress())
        showPage()
    }
    override fun onStart(){
        super.onStart()
        inForeground=true
        if (page.name=="lectures" && catalogueDay!=null &&
            (catalogueDay!=java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")) || (window==INTERESTS && wasStopped))) showPage()
        scheduleBoundary()
        startWorkspaceConnection()
    }
    override fun onStop(){
        if(::root.isInitialized)root.removeCallbacks(boundary)
        wasStopped=true
        inForeground=false
        cancelWorkspaceConnection()
        super.onStop()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        if (intent.action == Intent.ACTION_SEND) { importId=java.util.UUID.randomUUID().toString();incomingShare = intent
            if(!store.connectionConfigured()){firstSetup=true;switch(Page("settings"))}else open(Page("import")) }
        windowForAction(intent.action)?.let { if (!firstSetup) { window=it; switch(Page("lectures")) } }
        if(intent.action==Intent.ACTION_MAIN && inForeground && android.os.SystemClock.elapsedRealtime()-lastStartAt>1_500L){
            startWorkspaceConnection()
        }
    }
    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("window",window); out.putString("page",page.name); out.putString("id",page.id); out.putString("title",page.title)
        out.putString("history",historyQuery); out.putString("files",fileQuery)
        out.putStringArrayList("selected",ArrayList(selected.values.map(JSONObject::toString)))
        out.putString("selectionScope",sessionScope)
        out.putString("importId",importId)
        out.putBoolean("firstSetup",firstSetup)
    }
    override fun onDestroy() { cancelWorkspaceConnection();io.shutdownNow();super.onDestroy() }
    internal fun switch(next: Page) { stack.clear(); page = next; showPage() }
    internal fun open(next: Page) { stack.addLast(page); page = next; showPage() }
    @Deprecated("Android back compatibility")
    override fun onBackPressed() {
        if(firstSetup && page.name=="settings"){firstSetup=false;switch(Page("lectures"));return}
        if (stack.isNotEmpty()) { page = stack.removeLast(); showPage() }
        else if (page.name !in listOf("lectures","history","files")) switch(Page("lectures"))
        else super.onBackPressed()
    }
    internal fun showPage() {
        if(sessionScope!=store.activeCacheScope())bindSession()
        if(::root.isInitialized)root.removeCallbacks(boundary)
        epoch++
        reloadCatalogue=null
        markCatalogueOffline=null
        retryConnectionButton=null
        val pageTitle = when(page.name) {
            "lectures" -> "讲座雷达"; "history" -> "历史"; "files" -> page.title.ifBlank { "Files" }
            "preferences" -> "我的偏好"; "pendingDetail" -> "待核验详情"; "pending" -> "全部待核验线索"; "detail" -> "讲座详情"; "settings" -> "设置"; "import" -> "提交线索"; "revisions" -> "修订记录"; else -> "讲座雷达"
        }
        root = column().apply { setBackgroundColor(getColor(R.color.surface)) }
        setContentView(root)
        val header = line().apply { pad(16,3) }
        if (stack.isNotEmpty() || page.name !in listOf("lectures","history","files")) {
            header.addView(icon(R.drawable.ic_back,"返回"){ onBackPressed() }, dp(48),dp(48))
        }
        header.flex(label(pageTitle, if(page.name == "lectures") 27f else 23f, R.color.ink,true).apply {
            maxLines=2;markHeading()
        })
        if (page.name == "lectures" && store.connectionConfigured()) header.addView(icon(R.drawable.ic_refresh,"刷新工作站讲座"){ refreshWorkstation() }, dp(48),dp(48))
        if (page.name != "settings") header.addView(icon(R.drawable.ic_settings,"设置"){ open(Page("settings")) }, dp(48),dp(48))
        root.addView(header)
        startupNotice=label("",13f,R.color.muted).apply{pad(16,4)}
        root.addView(startupNotice)
        renderConnectionNotice()
        status = label("",13f,R.color.muted).apply { pad(16,4); visibility=android.view.View.GONE }
        root.addView(status)
        scroll = ScrollView(this).apply { isFillViewport=false; clipToPadding=false }
        body=column().apply { setPaddingRelative(dp(16),dp(8),dp(16),dp(24)) }
        scroll.addView(body); root.addView(scroll, LinearLayout.LayoutParams(-1,0,1f))
        actionBar=column().apply { pad(16,6);setBackgroundColor(getColor(R.color.surface));visibility=android.view.View.GONE }
        root.addView(actionBar)
        if(page.name in listOf("lectures","history","files")){
            root.divider()
            val nav = line().apply { setBackgroundColor(getColor(R.color.card));pad(8,3) }
            val tabs = listOf(Triple("lectures","讲座",R.drawable.ic_calendar),Triple("history","历史",R.drawable.ic_history),Triple("files","Files",R.drawable.ic_folder))
            for((target,title,res) in tabs){
                val active=page.name==target
                val tab=column().apply {
                    gravity=Gravity.CENTER;minimumHeight=dp(54);background=touch(R.color.card,9)
                    isFocusable=true;contentDescription=title;isSelected=active
                    val iconPlate=FrameLayout(this@MainActivity).apply{
                        if(active)background=shape(R.color.wash,10)
                        addView(ImageView(this@MainActivity).apply{
                            setImageResource(res);setColorFilter(getColor(if(active)R.color.accent else R.color.muted))
                        },FrameLayout.LayoutParams(dp(21),dp(21),Gravity.CENTER))
                    }
                    addView(iconPlate,dp(48),dp(26))
                    addView(label(title,12f,if(active)R.color.accent else R.color.muted,active).apply {gravity=Gravity.CENTER})
                    setOnClickListener{if(target!=page.name || page.id.isNotEmpty()) { if(target=="files")fileQuery=""; switch(Page(target)) }}
                }
                nav.flex(tab)
            }
            root.addView(nav)
        }
        when(page.name) {
            "lectures" -> { lectureScreen(); scheduleBoundary() }; "preferences" -> preferencesScreen(); "pending" -> pendingScreen(); "history" -> historyScreen(); "pendingDetail" -> pendingDetailScreen(); "detail" -> detailScreen()
            "files" -> fileScreen(); "settings" -> settingsScreen(); "import" -> importScreen(); "revisions" -> revisionsScreen()
        }
    }
    internal fun status(message:String, warning:Boolean=false) {
        status?.apply { text=message;visibility=if(message.isBlank())android.view.View.GONE else android.view.View.VISIBLE
            setTextColor(getColor(if(warning) R.color.warning else R.color.muted))
            setBackgroundColor(getColor(if(warning)R.color.warning_surface else R.color.surface)) }
    }
    private fun startupAddress()=store.connectionAddress().ifEmpty{BuildConfig.LECTURE_RADAR_DEFAULT_SERVER}

    internal fun renderConnectionNotice(){
        startupNotice?.apply{
            text=startupMessage
            visibility=if(startupMessage.isEmpty())android.view.View.GONE else android.view.View.VISIBLE
            setTextColor(getColor(if(startupFailed)R.color.warning else R.color.muted))
            setBackgroundColor(getColor(if(startupFailed)R.color.warning_surface else R.color.surface))
        }
        retryConnectionButton?.visibility=if(startupFailed)android.view.View.VISIBLE else android.view.View.GONE
    }
    private fun cancelWorkspaceConnection(){
        connectionGeneration++
        connectionTask?.cancel(true)
        connectionTask=null
    }
    internal fun startWorkspaceConnection(){
        if(!inForeground || connectionTask!=null)return
        val address=startupAddress()
        if(!StartupConnection.supports(address)){
            cacheFirstOnOpen=false
            startupFailed=false;startupMessage="";renderConnectionNotice()
            maintenance()
            return
        }
        val generation=++connectionGeneration
        val scope=store.activeCacheScope()
        lastStartAt=android.os.SystemClock.elapsedRealtime()
        cacheFirstOnOpen=true
        startupFailed=false;startupMessage="";renderConnectionNotice()
        android.os.Handler(mainLooper).postDelayed({
            if(connectionGeneration==generation && connectionTask!=null && inForeground){
                startupMessage="正在连接工作站…";renderConnectionNotice()
            }
        },450)
        connectionTask=io.submit{
            val result=runCatching{
                checkConnection(address){
                    generation==connectionGeneration && !Thread.currentThread().isInterrupted &&
                        store.activeCacheScope()==scope && startupAddress()==address
                }
            }.getOrNull()
            runOnUiThread{
                if(connectionGeneration!=generation || !inForeground || isDestroyed || isFinishing)return@runOnUiThread
                connectionTask=null
                if(startupAddress()!=address || store.activeCacheScope()!=scope)return@runOnUiThread
                if(result==StartupResult.Cancelled)return@runOnUiThread
                val ready=result==StartupResult.Reachable
                cacheFirstOnOpen=!ready
                startupFailed=!ready
                startupMessage=when(result){
                    StartupResult.Reachable->""
                    StartupResult.ExistingVpn->"当前 VPN 未能访问工作站，可在设置中重试"
                    StartupResult.TlsFailure->"无法验证工作站证书，请检查连接设置"
                    StartupResult.ReceiverUnavailable->"Tailscale 后台连接不可用，可在设置中检查"
                    else->"工作站暂时未连通，可在设置中重试"
                }
                renderConnectionNotice()
                if(ready && store.connectionConfigured()){
                    reloadCatalogue?.invoke()
                    maintenance()
                }else if(!ready){
                    markCatalogueOffline?.invoke()
                }
            }
        }
    }
    internal fun <T> task(work:()->T, success:(T)->Unit, failure:(Throwable)->Unit={ status(errorLabel(it),true) }) {
        val requestEpoch=epoch
        val requestedScope=sessionScope
        io.execute {
            val outcome=runCatching(work)
            runOnUiThread {
                if(!isFinishing && !isDestroyed && epoch==requestEpoch && requestedScope==store.activeCacheScope())outcome.fold(success,failure)
            }
        }
    }
    private fun bindSession(){
        val connection=runCatching{store.connection()}.getOrNull()
        calendar=CalendarIntegration(this,connection?.address.orEmpty())
        sessionScope=connection?.storageKey
        selected.clear();added.clear();viewed.clear();healthInfo=null
    }
    internal fun saveVerifiedConnection(address:String,token:String?){
        io.execute {
            val result=runCatching{api.verifyAndSaveConnection(address,token)}
            runOnUiThread {
                if(isDestroyed || isFinishing)return@runOnUiThread
                result.fold({health->
                    cancelWorkspaceConnection();cacheFirstOnOpen=false;startupFailed=false;startupMessage=""
                    bindSession();healthInfo=health;maintenance()
                    if(firstSetup){firstSetup=false;switch(Page(if(incomingShare!=null)"import" else "lectures"))}else showPage()
                    status("已连接工作站")
                },{failure->if(page.name=="settings")status("连接验证失败 · "+errorLabel(failure),true)})
            }
        }
    }
    internal fun sessionCurrent():Boolean{
        if(sessionScope==store.activeCacheScope())return true
        bindSession();showPage();return false
    }
    internal fun errorLabel(t:Throwable):String = when {
        t is java.io.IOException && t.message?.contains("非计费网络")==true -> "请连接非计费网络，或在设置中调整文件下载限制"
        t is java.io.IOException && t.message?.contains("不兼容")==true -> "工作站协议版本不兼容，请检查应用版本"
        t is RadarHttpException && t.status==401 -> "凭证未通过验证，请检查连接设置"
        t is RadarHttpException && t.status==403 -> "设备凭证缺少所需权限"
        t is RadarHttpException && t.status==412 -> "工作站设置已更新，请重新读取后再保存"
        t is RadarHttpException -> "工作站返回错误（HTTP " + t.status + "）"
        t is java.io.IOException -> "无法连接工作站，请检查地址和网络"
        else -> "操作未完成，请检查输入后重试"
    }
    internal fun setupNeeded():Boolean {
        if(store.connectionConfigured()) return false
        body.space(36);body.addView(label("连接工作站",24f,R.color.ink,true));body.space(8)
        body.addView(label("配置私网地址和设备凭证，即可同步讲座与资料。",16f,R.color.muted))
        body.space(16);body.addView(action("打开连接设置",true){open(Page("settings"))});return true
    }
    internal fun browseUrl(value:String) {
        val uri=runCatching { Uri.parse(value) }.getOrNull()
        if(uri==null || uri.scheme!="https" || uri.host.isNullOrEmpty()){toast("原文地址不可用");return}
        try { startActivity(Intent(Intent.ACTION_VIEW,uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
        catch(e:android.content.ActivityNotFoundException){copy(value);toast("没有兼容的查看器，已复制链接")}
    }
    internal fun copy(value:String){getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("讲座雷达",value))}
    @Deprecated("Activity compatibility")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==734 && resultCode==RESULT_OK && data?.data!=null){
            importId=java.util.UUID.randomUUID().toString();incomingShare=Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM,data.data)
            page=Page("import");showPage()
        }
    }
    override fun onRequestPermissionsResult(requestCode:Int,permissions:Array<out String>,grantResults:IntArray){
        super.onRequestPermissionsResult(requestCode,permissions,grantResults)
        if(requestCode==731){
            val after=permissionAction;permissionAction=null
            if(calendarGranted())after?.invoke() else toast("未授权日历。可重新授权或选择由系统逐场确认。")
        } else if(requestCode==732){
            if(grantResults.firstOrNull()==android.content.pm.PackageManager.PERMISSION_GRANTED){maintenance();toast("已启用每周结果通知")}
            else toast("系统通知未授权，仍可在应用中查看刷新状态")
        }
    }
    internal fun maintenance() {
        if(!store.connectionConfigured()) return
        val scope=store.activeCacheScope()
        RadarJobService.schedule(this)
        io.execute {
            runCatching {
                val result=api.health()
                runOnUiThread { if(!isDestroyed && scope==store.activeCacheScope()) healthInfo=result }
                if(scope==store.activeCacheScope())RadarMaintenance.syncAndNotify(applicationContext)
            }
        }
    }
    internal fun confirm(title:String,message:String,button:String,go:()->Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setNegativeButton("返回",null).setPositiveButton(button){_,_->go()}.show()
    }
    internal fun refreshWorkstation() {
        status("正在向工作站请求刷新…")
        val prefs=getSharedPreferences("refresh-requests",MODE_PRIVATE)
        val host=store.connectionAddress()
        val key=prefs.getString(host,null) ?: java.util.UUID.randomUUID().toString().also{prefs.edit().putString(host,it).apply()}
        task({api.refresh(key=key)}, {result ->
            prefs.edit().remove(host).apply()
            val id=result.str("refresh_run_id").ifEmpty{result.str("run_id")}
            status("工作站已受理刷新"); if(id.isNotEmpty()) pollRefresh(id,0)
        })
    }
    private fun pollRefresh(id:String,attempt:Int) {
        val owner=epoch
        val handler=android.os.Handler(mainLooper)
        handler.postDelayed({
            if(isFinishing || isDestroyed || epoch != owner)return@postDelayed
            task({api.refreshStatus(id)}, {s->
                when(s.str("status")){
                    "queued","running"->{status("工作站正在刷新");if(attempt<36)pollRefresh(id,attempt+1)}
                    "success","partial"->{healthInfo=JSONObject().put("refresh",s);showPage();maintenance()}
                    "failed"->status("本次刷新失败，保留上次清单",true)
                    else->status("刷新状态待确认",true)
                }
            })
        },if(attempt==0)1500L else 5000L)
    }
}
