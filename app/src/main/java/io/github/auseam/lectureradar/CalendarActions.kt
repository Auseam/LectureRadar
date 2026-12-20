package io.github.auseam.lectureradar

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.widget.EditText
import io.github.auseam.lectureradar.calendar.*
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

internal fun JSONObject.calendarRecord():LectureForCalendar {
    val day=runCatching{LocalDate.parse(str("activity_date"))}.getOrNull()
    fun stamp(k:String):Long? = runCatching{day?.atTime(LocalTime.parse(str(k)))?.atZone(ZoneId.of("Asia/Shanghai"))?.toInstant()?.toEpochMilli()}.getOrNull()
    val evidence=optJSONObject("reviewed_change")
    val state=when(str("event_status")){
        "announced"->LectureState.Announced;"rescheduled"->LectureState.Rescheduled;"cancelled"->LectureState.Cancelled;else->LectureState.Other
    }
    return LectureForCalendar(str("lecture_id"),optLong("revision"),str("verification")=="verified",state,str("title"),
        stamp("start_time"),stamp("end_time"),str("location").ifBlank{null},
        listOf(str("institution"),str("speaker"),str("source_url")).filter{it.isNotEmpty()}.joinToString("\n"),
        evidence!=null && evidence.str("event_status")==str("event_status") && evidence.str("source_url").startsWith("https://") &&
                evidence.str("proof_sha256").matches(Regex("[a-fA-F0-9]{64}")))
}
internal fun Context.calendarGranted()=listOf(Manifest.permission.READ_CALENDAR,Manifest.permission.WRITE_CALENDAR).all{checkSelfPermission(it)==PackageManager.PERMISSION_GRANTED}
internal fun MainActivity.withCalendarPermission(go:()->Unit) {
    if(calendarGranted()){go();return}
    permissionAction=go
    requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR,Manifest.permission.WRITE_CALENDAR),731)
}
internal fun MainActivity.chooseCalendar(selected:(CalendarIdentity)->Unit, unavailable:()->Unit={toast("没有可写日历，请在系统日历中检查账户")}) {
    task({calendar.writableCalendars()},{options->
        if(options.isEmpty()){unavailable();return@task}
        val names=options.map{c->listOf(c.displayName,c.identity.accountName.orEmpty()).filter{it.isNotBlank()}.distinct().joinToString(" · ")}.toTypedArray()
        AlertDialog.Builder(this).setTitle("写入哪个日历？").setItems(names){_,index->
            val target=options[index].identity
            task({calendar.selectCalendar(target)},{ok->if(ok)selected(target) else unavailable()})
        }.setNegativeButton("返回",null).show()
    })
}
internal val CalendarResult.text:String get()=when(this){
    CalendarResult.Added->"已加入";CalendarResult.Recovered->"已恢复关联";CalendarResult.AlreadyAdded->"已加入，未重复写入"
    CalendarResult.Updated->"已同步改期";CalendarResult.MarkedCancelled->"已标记取消";CalendarResult.NoChange->"无需更新"
    CalendarResult.NeedsDuration->"缺少个人预留时长";CalendarResult.StartUnknown->"开始时间待定，未写入"
    CalendarResult.Unverified->"公告待核验，未写入";CalendarResult.PermissionUnavailable->"没有日历权限"
    CalendarResult.TargetUnavailable->"目标日历不可写";CalendarResult.TargetChanged->"已选择其他日历，请核对原关联"
    CalendarResult.UserEdited->"日程已由用户修改，请在日历中核对";CalendarResult.OwnershipUncertain->"无法核实日程归属"
    CalendarResult.PreviouslyRemoved->"原日程已被移除，未重新创建";CalendarResult.ExistingUnbound->"发现同源日程，无法确认归属"
    CalendarResult.Unsupported->"此状态不支持写入"
    CalendarResult.ExternalHandoff->"已交给系统日历，保存结果待核"
}
internal fun MainActivity.beginCalendarAdd(rows:List<JSONObject>){
    if(!sessionCurrent())return
    val scope=sessionScope
    task({
        rows.map{previous->
            val id=previous.str("lecture_id")
            val live=runCatching{api.lecture(id)}.getOrNull()
            val row=listOfNotNull(previous,store.knownLecture(id),store.cached("lecture:$id"),live)
                .maxWith(compareBy<JSONObject>{it.optLong("revision")}.thenBy{it.str("event_status")=="cancelled"})
            row
        }
    },{verifiedRows->
        if(scope!=sessionScope)return@task
        val records = verifiedRows.map { it.calendarRecord() }
        for(record in records)if(!record.verified || record.status==LectureState.Cancelled)selected.remove(record.lectureId)
        selectedBar()
        confirmCalendarRecords(records,scope,verifiedRows.associateBy { it.str("lecture_id") })
    })
}
private fun MainActivity.confirmCalendarRecords(records:List<LectureForCalendar>,scope:String?,inputs:Map<String,JSONObject>){
    if(records.isEmpty())return
    if(records.none{it.verified && it.startMillis!=null && it.status!=LectureState.Cancelled}){
        val reasons=records.joinToString("\n\n"){it.title+"\n"+when{it.status==LectureState.Cancelled->"已核验取消";!it.verified->"尚未核验";else->"开始时间待定"}}
        AlertDialog.Builder(this).setTitle("所选讲座未写入日历").setMessage(reasons).setPositiveButton("完成",null).show();return
    }
    askDuration(records){duration->
        val action={ if(scope==sessionScope && sessionCurrent())withCalendarPermission {
            task({calendar.selectedCalendar() to calendar.writableCalendars()},{(chosen,available)->
                if(chosen!=null && available.any{it.identity==chosen}) writeBatch(records,chosen,duration,scope,inputs)
                else chooseCalendar({writeBatch(records,it,duration,scope,inputs)}){systemFallback(records,duration,scope)}
            })
        } }
        if(!calendarGranted()){
            AlertDialog.Builder(this).setTitle("加入系统日历").setMessage("授权后可核对重复日程，并只同步本应用已关联的讲座。")
                .setPositiveButton("选择日历"){_,_->action()}.setNeutralButton("由系统逐场确认"){_,_->systemFallback(records,duration,scope)}.setNegativeButton("返回",null).show()
        } else action()
    }
}
private fun MainActivity.askDuration(records:List<LectureForCalendar>,done:(Int?)->Unit){
    val count=records.count{it.verified && it.startMillis!=null && it.endMillis==null && it.status!=LectureState.Cancelled}
    if(count==0){done(null);return}
    val options=CalendarPreferences(this).read()
    if(options.unknownEnd==UnknownEnd.Skip){done(null);return}
    if(options.unknownEnd==UnknownEnd.Fixed){done(options.duration);return}
    val field=EditText(this).apply{inputType=android.text.InputType.TYPE_CLASS_NUMBER;hint="分钟，例如 60";setSingleLine()}
    val dialog=AlertDialog.Builder(this).setTitle("为 $count 场设置个人预留时长").setMessage("公告未提供结束时间。该时长仅用于你的日历。")
        .setView(field).setPositiveButton("使用时长",null).setNeutralButton("跳过这些场次"){_,_->done(null)}.setNegativeButton("返回",null).create()
    dialog.setOnShowListener{dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener{
        val mins=field.text.toString().toIntOrNull()
        if(mins==null || mins !in 1..1440) field.error="请输入 1 至 1440 分钟"
        else {dialog.dismiss();done(mins)}
    }};dialog.show()
}
private fun MainActivity.writeBatch(records:List<LectureForCalendar>,target:CalendarIdentity,duration:Int?,scope:String?,inputs:Map<String,JSONObject>){
    if(calendarSession || scope!=sessionScope || !sessionCurrent())return
    calendarSession=true;status("正在写入所选日历…")
    val originCalendar=calendar
    val reminder=CalendarPreferences(this).read().reminder
    io.execute {
        if (scope != null) LegacySignals(applicationContext).beforeCalendarWrite(scope)
        val result=records.map{rec->
            val outcome=if(store.activeCacheScope()!=scope)CalendarResult.TargetChanged
                else if(rec.status==LectureState.Cancelled)CalendarResult.Unverified
                else runCatching{originCalendar.add(rec,target,duration,reminder)}.getOrDefault(CalendarResult.Unsupported)
            // Checking an old association is not a fresh commitment.
            if (scope != null && outcome == CalendarResult.Added) {
                inputs[rec.lectureId]?.let { PreferenceBook(applicationContext, scope).mark(it, Signal.GOING) }
            }
            rec to outcome
        }
        runOnUiThread{
            calendarSession=false;if(isFinishing || isDestroyed || store.activeCacheScope()!=scope)return@runOnUiThread
            for((r,v) in result) if(v in setOf(CalendarResult.Added,CalendarResult.Recovered,CalendarResult.AlreadyAdded,CalendarResult.Updated,CalendarResult.NoChange)){added.add(r.lectureId);selected.remove(r.lectureId)}
            showPage()
            AlertDialog.Builder(this).setTitle("日历写入结果").setMessage(result.joinToString("\n\n"){(rec,v)->
                rec.title+"\n"+when{
                    rec.status==LectureState.Cancelled->"公告已确认取消，已跳过"
                    v==CalendarResult.NeedsDuration && duration==null->"未提供结束时间，已跳过"
                    v==CalendarResult.Unsupported && reminder!=null->"此日历未能设置个人提醒，可选其他日历或改为由系统决定后重试"
                    else->v.text
                }
            })
                .setPositiveButton("完成",null).show()
        }
    }
}
private fun MainActivity.systemFallback(records:List<LectureForCalendar>,duration:Int?,scope:String?){
    if(scope!=sessionScope || !sessionCurrent())return
    val originCalendar=calendar
    task({records.filter{originCalendar.insertIntent(it,duration)!=null}},{supported->
        if(supported.isEmpty()){toast("所选讲座已交给系统，或缺少可写入的信息");return@task}
        AlertDialog.Builder(this).setTitle("选择一场交给系统日历").setItems(supported.map{it.title}.toTypedArray()){_,i->
            if(scope!=sessionScope || !sessionCurrent())return@setItems
            task({originCalendar.prepareHandoff(supported[i],duration,CalendarPreferences(this).read().reminder)},{handoff->
                if(handoff==null)toast("已有写入或交接记录，请先核对") else try{
                    startActivity(handoff.intent);toast(if(handoff.reminderRequiresManualSetting)"请在系统日历中手动设置个人提醒并保存" else "请在系统日历中确认，保存结果可在讲座详情核对")
                }catch(e:android.content.ActivityNotFoundException){
                    task({originCalendar.releaseUndispatched(handoff)},{toast("设备没有兼容的系统日历入口")})
                }
            })
        }.setNegativeButton("返回",null).show()
    })
}
