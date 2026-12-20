package io.github.auseam.lectureradar

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class RadarUiTest {
    private fun views(root:View):List<View> = listOf(root) + if(root is ViewGroup)
        (0 until root.childCount).flatMap{views(root.getChildAt(it))} else emptyList()

    private fun awaitUi(activity:MainActivity,condition:()->Boolean){
        val deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while(!condition() && System.nanoTime()<deadline){
            org.robolectric.Shadows.shadowOf(activity.mainLooper).idle()
            Thread.sleep(5)
        }
        assertTrue(condition())
    }

    @Test fun firstLaunchOffersCredentialOnceAndKeepsNextWeekAsTheLectureDefault(){
        val controller=Robolectric.buildActivity(MainActivity::class.java)
        controller.get().checkConnection={_,_->StartupResult.ReceiverUnavailable}
        controller.setup()
        val a=controller.get()
        assertEquals("settings",a.page.name)
        val configured=views(a.findViewById(android.R.id.content))
        val offered=configured.single{it.contentDescription=="私网服务地址"} as android.widget.EditText
        assertEquals(BuildConfig.LECTURE_RADAR_DEFAULT_SERVER,offered.text.toString())
        val credential=configured.single{it.contentDescription=="设备凭证"} as android.widget.EditText
        assertTrue(credential.text.isEmpty())
        if(BuildConfig.LECTURE_RADAR_DEFAULT_SERVER.isNotEmpty()){
            assertTrue(credential.isFocused)
            assertEquals(View.GONE,(offered.parent as View).visibility)
            (configured.single{it is TextView && it.text=="更改工作站地址"}).performClick()
            assertEquals(View.VISIBLE,(offered.parent as View).visibility)
        }
        a.onBackPressed()
        val nodes=views(a.findViewById(android.R.id.content))
        assertEquals("next_week",a.window)
        for(name in listOf("讲座","历史","Files"))assertTrue(nodes.any{it.contentDescription==name && it.isClickable})
        assertTrue(nodes.any{it is TextView && it.text=="打开连接设置"})
        nodes.first{it.contentDescription=="历史" && it.isClickable}.performClick()
        assertEquals("history",a.page.name)
        controller.pause().stop().destroy()
    }

    @Test fun startupReadinessPreservesTypedCredentialsAndResumingWithoutStoppingDoesNotReconnect(){
        org.junit.Assume.assumeTrue(StartupConnection.supports(BuildConfig.LECTURE_RADAR_DEFAULT_SERVER))
        val entered=java.util.concurrent.CountDownLatch(1)
        val ready=java.util.concurrent.CountDownLatch(1)
        val checks=java.util.concurrent.atomic.AtomicInteger()
        val controller=Robolectric.buildActivity(MainActivity::class.java)
        val activity=controller.get()
        activity.checkConnection={_,active->
            checks.incrementAndGet()
            entered.countDown()
            ready.await(3,java.util.concurrent.TimeUnit.SECONDS)
            if(active())StartupResult.Reachable else StartupResult.Cancelled
        }
        controller.setup()
        try{
            assertTrue(entered.await(2,java.util.concurrent.TimeUnit.SECONDS))
            val credential=views(activity.findViewById(android.R.id.content))
                .single{it.contentDescription=="设备凭证"} as android.widget.EditText
            credential.setText("unfinished-test-input")
            controller.pause().resume()
            ready.countDown()
            awaitUi(activity){!activity.cacheFirstOnOpen}
            assertEquals(1,checks.get())
            assertSame(credential,views(activity.findViewById(android.R.id.content)).single{it.contentDescription=="设备凭证"})
            assertEquals("unfinished-test-input",credential.text.toString())
        }finally{ready.countDown();controller.pause().stop().destroy()}
    }

    @Test fun returningOfflinePreservesTheVisibleLectureAndReplacesTheOldConnectedStatus(){
        val context=androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store=RadarStore(context){javax.crypto.spec.SecretKeySpec(ByteArray(32){9},"AES")}
        val connection=store.prepareConnection("https://workstation.test.ts.net","local-fixture")
        store.activateConnection(connection)
        val dates=windowRange("next_week",java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")))
        val row=JSONObject().put("lecture_id","qa").put("title","测试缓存讲座").put("verification","verified").put("activity_date",dates.first.toString())
        val page=JSONObject().put("from",dates.first.toString()).put("to_exclusive",dates.second.toString())
            .put("items",org.json.JSONArray().put(row))
        store.putPage(connection.value.storageKey,"lectures:next_week:",page)
        val controller=Robolectric.buildActivity(MainActivity::class.java)
        val activity=controller.get()
        val attempts=java.util.concurrent.atomic.AtomicInteger()
        activity.checkConnection={_,_->attempts.incrementAndGet();StartupResult.ExistingVpn}
        controller.create()
        activity.store=store
        activity.api=RadarApi(store,{throw AssertionError("Offline startup must read local storage")},{0L})
        activity.showPage()
        controller.start().resume().visible()
        fun labels()=views(activity.findViewById(android.R.id.content)).filterIsInstance<TextView>()
        try{
            awaitUi(activity){labels().any{it.text=="测试缓存讲座"} && labels().any{it.text.contains("当前 VPN")}}
            val retained=labels().single{it.text=="测试缓存讲座"}
            activity.status("已连接工作站 · 有效快照")
            controller.pause().stop()
            controller.restart().start().resume()
            awaitUi(activity){attempts.get()==2 && labels().none{it.text.startsWith("已连接工作站")} && labels().any{it.text.startsWith("本机缓存")}}
            assertSame(retained,labels().single{it.text=="测试缓存讲座"})
        }finally{controller.pause().stop().destroy()}
    }

    @Test fun localCalendarSettingsPreserveExplicitChoicesAndDefaultToAsking(){
        val context=androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs=CalendarPreferences(context)
        assertEquals(UnknownEnd.Ask,prefs.read().unknownEnd);assertNull(prefs.read().reminder)
        prefs.saveDuration(UnknownEnd.Fixed,75);prefs.saveReminder(15)
        assertEquals(PersonalCalendarOptions(UnknownEnd.Fixed,75,15),CalendarPreferences(context).read())
        prefs.saveDuration(UnknownEnd.Skip);prefs.saveReminder(0)
        assertEquals(PersonalCalendarOptions(UnknownEnd.Skip,75,0),CalendarPreferences(context).read())
        assertThrows(IllegalArgumentException::class.java){prefs.saveDuration(UnknownEnd.Fixed,0)}
        assertThrows(IllegalArgumentException::class.java){prefs.saveReminder(10081)}
        prefs.saveReminder(null);prefs.saveDuration(UnknownEnd.Ask)
        assertNull(prefs.read().reminder)
    }

    @Test fun onlyAReviewedMatchingChangeHasCalendarProof(){
        val row=JSONObject().put("lecture_id","qa").put("revision",2).put("verification","verified")
            .put("event_status","rescheduled").put("activity_date","2026-12-16").put("start_time","14:00")
        assertFalse(row.calendarRecord().revisionEvidenceVerified)
        row.put("reviewed_change", JSONObject().put("event_status","cancelled").put("source_url","https://example.test/x").put("proof_sha256","a".repeat(64)))
        assertFalse(row.calendarRecord().revisionEvidenceVerified)
        row.getJSONObject("reviewed_change").put("event_status","rescheduled")
        assertTrue(row.calendarRecord().revisionEvidenceVerified)
        assertNull(row.calendarRecord().endMillis)
        assertEquals(java.time.Instant.parse("2026-12-16T06:00:00Z").toEpochMilli(),row.calendarRecord().startMillis)
    }

    @Test fun shanghaiWeekBoundariesChangeOnMondayAndFutureIncludesThirtyDates(){
        val sunday=java.time.LocalDate.parse("2026-12-13")
        val monday=sunday.plusDays(1)
        assertEquals(monday to monday.plusDays(7),windowRange("next_week",sunday))
        assertEquals(monday.plusDays(7) to monday.plusDays(14),windowRange("next_week",monday))
        assertEquals(monday to monday.plusDays(30),windowRange("future_30d",monday))
        assertEquals("2026-12-14 00:00",prettyTime("2026-12-13T16:00:00Z"))
    }

    @Test fun incomingShareRequiresAnExternalContentProviderAndAReadGrant(){
        val context=androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        for(value in listOf("file:///sandbox/synthetic.pdf","content://"+context.packageName+".files/fixture",
            "content://0@"+context.packageName+".files/fixture","content://example.invalid/fixture")){
            assertFalse(context.grantedExternalShare(android.net.Uri.parse(value)))
        }
    }
}
