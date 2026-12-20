package io.github.auseam.lectureradar

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import io.github.auseam.lectureradar.calendar.CalendarIntegration
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

internal object RadarMaintenance {
    private const val CHANNEL="weekly-lecture-results"
    @Synchronized fun syncAndNotify(context:Context) {
        val store=RadarStore(context)
        if(!store.connectionConfigured())return
        val api=RadarApi(store)
        val connection=store.connection()
        val address=connection.address
        val scope=connection.storageKey
        api.sync()
        if(store.activeCacheScope()!=scope)return
        val calendar=CalendarIntegration(context,address)
        for(id in calendar.trackedIds()){
            if(Thread.currentThread().isInterrupted || store.activeCacheScope()!=scope)return
            val item=store.knownLecture(id)?:continue
            if(store.activeCacheScope()==scope)calendar.syncOriginal(item.calendarRecord())
        }
        val manager=context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,"每周采集结果",NotificationManager.IMPORTANCE_DEFAULT))
        if(!manager.areNotificationsEnabled() || manager.getNotificationChannel(CHANNEL)?.importance==NotificationManager.IMPORTANCE_NONE)return
        if(Build.VERSION.SDK_INT>=33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)return
        var cursor=store.noticeCursor(scope)
        repeat(20){
            if(Thread.currentThread().isInterrupted || store.activeCacheScope()!=scope)return
            val result=api.notifications(cursor,scope)
            for(event in result.objects("items")){
                if(store.activeCacheScope()!=scope)return
                val id=event.str("refresh_run_id")
                if(id.isEmpty() || store.hasSeenNotice(id,scope))continue
                val message=when(event.str("status")){"success"->"每周采集完成";"partial"->"每周采集部分完成";"failed"->"本周采集失败";else->continue}
                val number=if(event.isNull("next_week_count"))"" else " · 下周 "+event.optInt("next_week_count")+" 场"
                val open=Intent(context,MainActivity::class.java).setAction("io.github.auseam.lectureradar.NEXT_WEEK").addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                val pending=PendingIntent.getActivity(context,72,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                val notification=Notification.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_calendar).setContentTitle("讲座雷达")
                    .setContentText(message+number).setContentIntent(pending).setAutoCancel(true).build()
                manager.notify(scope+":"+id,72,notification);store.markNoticeSeen(id,scope)
            }
            val next=result.str("next_cursor")
            if(next.isNotEmpty())store.saveNoticeCursor(next,scope)
            if(!result.optBoolean("has_more") || next.isEmpty() || next==cursor)return
            cursor=next
        }
    }
}
class RadarJobService:JobService(){
    private val executor=Executors.newSingleThreadExecutor()
    private var running:Future<*>?=null
    @Volatile private var cancelled=false
    override fun onStartJob(params:JobParameters):Boolean{
        cancelled=false
        running=executor.submit{
            val result=runCatching{RadarMaintenance.syncAndNotify(applicationContext)}
            if(!cancelled)jobFinished(params,result.isFailure)
        }
        return true
    }
    override fun onStopJob(params:JobParameters):Boolean{cancelled=true;running?.cancel(true);return true}
    override fun onDestroy(){cancelled=true;executor.shutdownNow();super.onDestroy()}
    companion object {
        fun schedule(ctx:Context) {
            val scheduler=ctx.getSystemService(JobScheduler::class.java)
            if(scheduler.getPendingJob(41103)!=null)return
            val job=JobInfo.Builder(41103,ComponentName(ctx,RadarJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
                .setPeriodic(TimeUnit.HOURS.toMillis(12),TimeUnit.HOURS.toMillis(3))
                .setBackoffCriteria(TimeUnit.MINUTES.toMillis(30),JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            scheduler.schedule(job)
        }
    }
}
