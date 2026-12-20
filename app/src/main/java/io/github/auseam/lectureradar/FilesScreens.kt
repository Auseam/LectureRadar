package io.github.auseam.lectureradar

import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.*
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun MainActivity.fileScreen() {
    if (page.id == "@offline") {
        task({ store.pinnedFiles() }, { files ->
            if (files.isEmpty()) {
                body.space(24)
                body.addView(label("还没有离线保存的资料", 16f, R.color.ink))
            }
            files.forEach { item -> body.addFileRow(item, pinned = true, offlineView = true) { fileOptions(item) } }
        })
        return
    }
    val related = page.id.startsWith("@lecture:")
    val parent = page.id.takeIf { it.isNotEmpty() && !related }
    if (setupNeeded()) return
    if (!related) {
        body.addView(searchLine("搜索资料库", fileQuery) { q -> fileQuery = q; showPage() })
        body.space(8)
    }
    if (page.id.isEmpty()) {
        body.addView(textAction("已保存的离线资料") { open(Page("files", "@offline", "离线资料")) })
        body.space(8)
    }
    val list = column()
    body.addView(list)
    fun load(cursor: String?) {
        task({
            val response=runCatching{if(related)api.relatedFiles(page.id.removePrefix("@lecture:"),cursor) else api.files(parent,fileQuery,cursor)}
            val key=if(related)"related-files:"+page.id.removePrefix("@lecture:")+":"+cursor.orEmpty() else "files:"+parent.orEmpty()+":"+fileQuery+":"+cursor.orEmpty()
            val data=response.getOrNull() ?: store.cached(key)
            Triple(data,response.exceptionOrNull(),data?.objects("items").orEmpty().associate{it.str("file_id") to store.isPinned(it.str("file_id"))})
        }, { (result, fail, pinned) ->
            if (fail != null) status(errorLabel(fail) + " · 仅显示已缓存的目录或搜索结果", true) else status("")
            val items = result?.objects("items").orEmpty()
            if (items.isEmpty() && cursor == null) {
                val empty = when {
                    result == null -> "此目录尚未缓存"
                    related -> "该讲座暂无关联资料"
                    fileQuery.isNotEmpty() -> "未找到匹配资料"
                    else -> "目录为空"
                }
                list.space(24)
                list.addView(label(empty, 16f, R.color.ink))
            }
            for (item in items) {
                list.addFileRow(item, pinned = pinned[item.str("file_id")] == true) {
                    if (item.str("kind") == "directory") {
                        fileQuery = ""
                        open(Page("files", item.str("directory_id"), item.str("display_name")))
                    } else fileOptions(item)
                }
            }
            if (result?.optBoolean("has_more") == true && result.str("next_cursor").isNotEmpty()) {
                val more = textAction("加载更多") {}
                more.setOnClickListener { list.removeView(more); load(result.str("next_cursor")) }
                list.addView(more)
            }
        })
    }
    load(null)
}

private fun LinearLayout.addFileRow(item: JSONObject, pinned: Boolean, offlineView: Boolean = false, open: () -> Unit) {
    val folder = item.str("kind") == "directory"
    val title = if (folder) item.str("display_name") else item.str("filename")
    val meta = if (folder) "" else buildList {
        val extension = title.substringAfterLast('.', "").takeIf { it.length in 1..8 }
        if (extension != null) add(extension.uppercase(java.util.Locale.ROOT))
        val bytes = item.optLong("size_bytes", -1)
        if (bytes >= 0) add(Formatter.formatShortFileSize(context, bytes))
        if (offlineView) {
            val version = item.optLong("version")
            if (version > 0) add("版本 $version")
        } else if (pinned) add("已离线保存")
    }.joinToString(" · ")
    val row = context.line().apply {
        background = context.touch(R.color.surface, 8)
        minimumHeight = context.dp(60)
        pad(8, 10)
        isFocusable = true
        contentDescription = if (meta.isEmpty()) title else "$title，$meta"
        setOnClickListener { open() }
    }
    row.addView(ImageView(context).apply {
        setImageResource(if (folder) R.drawable.ic_folder else R.drawable.ic_file)
        setColorFilter(context.getColor(R.color.muted))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, context.dp(22), context.dp(22))
    row.gap(12)
    row.flex(context.column().apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(context.label(title, 17f, R.color.ink, true))
        if (meta.isNotEmpty()) {
            space(3)
            addView(context.label(meta, 13f, R.color.muted))
        }
    })
    row.gap(8)
    row.addView(ImageView(context).apply {
        setImageResource(R.drawable.ic_chevron)
        setColorFilter(context.getColor(R.color.muted))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, context.dp(18), context.dp(18))
    addView(row)
    divider()
}
private fun MainActivity.fileOptions(item:JSONObject){
    val id=item.str("file_id")
    task({Triple(store.offlineFile(id),store.offlineMetadata(id),store.isPinned(id))},{(saved,metadata,pinned)->
        val version=metadata?.optLong("version")
        val newest=item.optLong("version")
        val options=mutableListOf<Pair<String,()->Unit>>()
        if(saved!=null && metadata!=null)options.add((if(version==newest)"打开已下载版本" else "打开本地旧版 v$version") to {openFile(saved,metadata.str("media_type"),metadata.str("filename"))})
        if(saved==null || version!=newest)options.add("下载并打开 v$newest" to {
            status("正在下载并校验文件…");task({api.downloadFile(item,pinned)},{file->status("");openFile(file,item.str("media_type"),item.str("filename"))},{e->fileFailure(id,e)})
        })
        if(pinned)options.add("取消离线保存" to {task({store.setPinned(id,false)},{showPage()})})
        else options.add("保存本版供离线使用" to {status("正在保存离线资料…");task({api.downloadFile(item,true)},{showPage();toast("已保存供离线使用")},{e->fileFailure(id,e)})})
        AlertDialog.Builder(this).setTitle(item.str("filename")).setItems(options.map{it.first}.toTypedArray()){_,i->options[i].second()}.setNegativeButton("返回",null).show()
    })
}
private fun MainActivity.openFile(file:File,mimeHint:String,name:String){
    val mime=mimeHint.ifEmpty{MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.',"").lowercase()) ?: "application/octet-stream"}
    val uri=FileProvider.getUriForFile(this,packageName+".files",file)
    val request=Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    request.clipData=ClipData.newRawUri("资料",uri)
    try{startActivity(request)}catch(e:android.content.ActivityNotFoundException){toast("文件已下载，设备暂无可打开此格式的应用")}
}
internal fun MainActivity.openPoster(doc:JSONObject){
    status("正在读取已核验海报…")
    task({api.downloadEvidence(doc.str("sha256"))},{f->status("");openFile(f,"",f.name)})
}
private fun MainActivity.fileFailure(id:String,failure:Throwable){
    if(failure !is RadarHttpException || failure.status!=410){status(errorLabel(failure),true);return}
    task({api.file(id)},{latest->
        AlertDialog.Builder(this).setTitle("工作站文件已有新版本").setMessage("已下载的旧版仍可打开。")
            .setPositiveButton("查看当前版本"){_,_->fileOptions(latest)}.setNegativeButton("返回目录"){_,_->showPage()}.show()
    },{status("这个版本已下线，可打开本机旧版或返回目录刷新",true)})
}
internal fun MainActivity.revisionsScreen(){
    val id=page.id
    fun load(cursor:String?){
        task({val r=runCatching{api.revisions(id,cursor)}; (r.getOrNull() ?: store.cached("revisions:$id:"+cursor.orEmpty())) to r.exceptionOrNull()},{(s,err)->
            if(err!=null)status(errorLabel(err)+" · 仅显示缓存",true)
            for(row in s?.objects("items").orEmpty()){
                val obj=row.optJSONObject("lecture") ?: row
                body.addView(section("修订 "+row.optInt("revision").toString()+" · "+when(row.str("change_kind")){"discovered"->"首次收录";"new_field"->"原文补充";"cancelled"->"确认取消";"rescheduled"->"确认改期";else->"修订"}))
                body.addView(label(obj.str("title"),17f));body.addView(label(listOf(obj.str("activity_date"),obj.str("start_time"),obj.str("location")).filter{it.isNotBlank()}.joinToString(" · "),14f,R.color.muted))
                val notice=obj.str("revision_notice_url");if(notice.startsWith("https://"))body.addView(textAction("查看变更原文"){browseUrl(notice)})
                body.space(12);body.divider();body.space(8)
            }
            val next=s?.str("next_cursor").orEmpty();if(next.isNotEmpty()){val more=action("加载更多"){};more.setOnClickListener{body.removeView(more);load(next)};body.addView(more)}
        })
    }
    load(null)
}
internal fun MainActivity.importScreen(){
    if(setupNeeded())return
    val incoming=incomingShare
    @Suppress("DEPRECATION")
    val uri=incoming?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
    val sharedText=incoming?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
    val text=EditText(this).apply{
        id=View.generateViewId()
        hint="原文链接或待核线索"
        setText(sharedText)
        minLines=2
        styleField()
    }
    if(uri==null){
        body.addView(label("待核线索",15f,R.color.ink,true).apply{labelFor=text.id})
        body.space(6)
    }
    var attachment:Pair<String,String>?=null
    if(uri==null)body.addView(text) else {
        val allowed=grantedExternalShare(uri)
        if(!allowed){body.addView(label("无法读取此外部分享。请从文件选择器重新选择已授权的海报或 PDF。",16f,R.color.warning).apply{background=shape(R.color.warning_surface,8);pad(12,10)});body.addView(textAction("重新选择"){incomingShare=null;showPage()});return}
        attachment=runCatching{
            val mime=contentResolver.getType(uri).orEmpty();require(mime in setOf("image/jpeg","image/png","application/pdf"))
            val name=contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use{if(it.moveToFirst())it.getString(0)else null}
            (name?.substringAfterLast('/')?.take(160)?.takeIf{it.isNotBlank()} ?: "分享附件") to mime
        }.getOrNull()
        if(attachment==null){body.addView(label("目前支持 JPEG、PNG 或 PDF",16f,R.color.warning));return}
        body.addView(detailLine("将提交的附件",attachment.first+" · "+attachment.second))
    }
    body.addView(label("提交目标："+store.connectionAddress(),13f,R.color.muted))
    body.space(14)
    val preference=getSharedPreferences("inbox-requests",android.content.Context.MODE_PRIVATE)
    val button=action("提交至工作站",true){}
    button.setOnClickListener{
        val value=text.text.toString().trim()
        if(uri==null && value.isBlank()){text.error="请输入原文链接或线索";return@setOnClickListener}
        button.isEnabled=false;status("正在提交…")
        val fingerprint=java.security.MessageDigest.getInstance("SHA-256").digest((importId+"\n"+store.connectionAddress()+"\n"+(uri?.toString() ?:value)).toByteArray()).joinToString(""){"%02x".format(it)}
        val key=preference.getString(fingerprint,null) ?: UUID.randomUUID().toString().also{preference.edit().putString(fingerprint,it).apply()}
        task({
            if(uri==null)api.submitSharedText(value,key)
            else {
                val metadata=requireNotNull(attachment)
                require(grantedExternalShare(uri))
                contentResolver.openInputStream(uri)?.use{api.submitSharedFile(metadata.first,metadata.second,it,key)} ?: error("无法读取附件")
            }
        },{result->
            preference.edit().remove(fingerprint).apply()
            incomingShare=null;intent.action=null;status("工作站已收件，等待核验");toast("已提交："+result.str("inbox_id").take(8))
        },{err->button.isEnabled=true;status(errorLabel(err)+" · 尚未确认提交，可重试",true)})
    };body.addView(button)
    if(uri==null){body.space(8);body.addView(textAction("选择海报或 PDF"){val i=Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);i.putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("image/png","image/jpeg","application/pdf"));startActivityForResult(i,734)})}
}

internal fun android.content.Context.grantedExternalShare(uri:Uri):Boolean{
    val authority=uri.authority?.substringAfterLast('@') ?: return false
    if(uri.scheme!="content" || authority.isBlank() || authority==packageName+".files")return false
    val source=packageManager.resolveContentProvider(authority,0) ?: return false
    if(source.packageName==packageName)return false
    return checkUriPermission(uri,android.os.Process.myPid(),android.os.Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION)==android.content.pm.PackageManager.PERMISSION_GRANTED
}
