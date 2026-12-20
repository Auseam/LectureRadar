package io.github.auseam.lectureradar

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class InterestTest {
    private val now = LocalDateTime.parse("2026-12-20T09:00")
    private fun item(id:String, name:String="数字素养", day:String="2026-12-21", start:String="15:00") =
        JSONObject().put("lecture_id",id).put("title",name).put("activity_date",day).put("start_time",start)
            .put("verification","verified").put("event_status","announced")

    @Test fun excludeBothEarlierNoticesAndUndatedPendingFromWeek() {
        val rows = listOf(item("9","预告","2026-12-09"),item("3","预告","2026-12-03"),
            item("unknown").put("activity_date",JSONObject.NULL).put("published_date","2026-12-14"),
            item("p",day="2026-12-19").put("verification","pending"),
            item("mon",day="2026-12-14"),item("sun",day="2026-12-20"),item("next"))
        assertEquals(listOf("mon","sun"),datedRows(rows,windowRange("current_week",now.toLocalDate())).map{it.str("lecture_id")})
        assertEquals(listOf("next"),datedRows(rows,windowRange("next_week",now.toLocalDate())).map{it.str("lecture_id")})
    }

    @Test fun selectedByInterestThenOrderedByTimeWithUnknownTimesLast() {
        val rows = listOf(item("late","太阳能电池",start="17:30"),item("law","知识产权案例研讨",start="13:00"),
            item("future","科学史","2026-12-22"),item("tbc","摄影展",start=""),
            item("soon","绿色建筑","2026-12-20"),item("soon","绿色建筑","2026-12-20"))
        val picks=interestPicks(rows,now)
        assertEquals(listOf("soon","law","late","tbc","future"),picks.map{it.first.str("lecture_id")})
        assertTrue(picks.all{it.second.why.isNotBlank()})
    }

    @Test fun onlyFreshEligibleTalksAndNoBiographyKeywords() {
        val rows=listOf(item("over",day="2026-12-20",start="08:00"),item("unknown",day="2026-12-20",start=""),
            item("c").put("event_status","cancelled"),item("p").put("verification","pending"),
            item("far",day="2027-01-19"),item("no","物资采购").put("speaker_biography","清洁能源"),
            item("good","信息检索","2027-01-18").put("event_status","rescheduled"),item("same","音乐会").put("announcement_summary","科学史"))
        assertEquals(listOf("same","good"),interestPicks(rows,now).map{it.first.str("lecture_id")})
    }

    @Test fun shortlistIsBoundedAndKeepsStrongMatches() {
        val rows=(1..10).map{item("music$it","机器学习")} + listOf(item("1","交通规划"),item("2","海洋探索"),
            item("3","太阳能电池"),item("4","数字素养"),item("5","科学史"),item("6","行星探索"))
        val picks=interestPicks(rows,now)
        assertEquals(5,picks.size)
        assertEquals(setOf("1","2","3","4","6"), picks.map{it.first.str("lecture_id")}.toSet())
        assertEquals(2,interestPicks(rows.take(10),now).size)
    }

    @Test fun pendingReviewDoesNotInheritVerifiedActions() {
        val official=item("a")
        val review=readOnlyLead(official)
        assertEquals("pending",review.str("verification"))
        assertEquals("pending",review.str("event_status"))
        assertEquals("verified",official.str("verification"))
        assertTrue(interestPicks(listOf(review),now).isEmpty())
    }

    @Test fun neverJoinTwoIncompleteSnapshots() {
        val first=JSONObject().put("valid_snapshot_at","2026-12-20T08:00:00+08:00")
        val second=JSONObject().put("valid_snapshot_at","2026-12-20T08:01:00+08:00")
        assertFalse(sameSnapshot(first,second))
        assertFalse(sameSnapshot(null,null))
        assertTrue(sameSnapshot(second,second))
    }

    private fun book(scope: String = "learning") = PreferenceBook(
        androidx.test.core.app.ApplicationProvider.getApplicationContext(), scope)

    @Test fun likeLearnsANewTopicAcrossTitlesAndWithdrawalRemovesItsWeight() {
        val a = item("p","钢琴独奏会")
        val b = item("b","青年交响乐团音乐会")
        val store = book()
        assertTrue(interestPicks(listOf(b),now).single().second.discovery)
        store.mark(a,Signal.LIKE)
        val saved = book().entries()
        val pick = interestPicks(listOf(b),now,LearnedInterests(saved)).single()
        assertFalse(pick.second.discovery)
        assertEquals("音乐",pick.second.topic)
        assertTrue(pick.second.why.contains("音乐"))
        store.forget("p")
        assertTrue(interestPicks(listOf(b),now,LearnedInterests(book().entries())).single().second.discovery)
    }

    @Test fun newVocabularyLearnedWithoutCategoryAndNoUniversityBoilerplate() {
        val store = book()
        store.mark(item("a","示例大学学术讲座：弦振动与琴弦声学"),Signal.LIKE)
        store.mark(item("b","Advanced zeolite membrane catalysis"),Signal.LIKE)
        val candidates = listOf(item("related","琴弦声学的新应用"),
            item("en","Computational zeolite catalysis"),item("unrelated","示例大学学术讲座：公共政策"))
        val picks = interestPicks(candidates,now,LearnedInterests(store.entries()))
        assertEquals(setOf("related","en"),picks.filterNot { it.second.discovery }.map { it.first.str("lecture_id") }.toSet())
        assertEquals("unrelated",picks.single { it.second.discovery }.first.str("lecture_id"))
    }

    @Test fun calendarIsOnePositivePreferenceAndCannotResurrectAnOptOut() {
        val store = book()
        val a = item("test","前沿交流会").put("announcement_summary","清洁能源")
        store.mark(a,Signal.GOING)
        assertEquals("清洁能源",store.entries().single().topic)
        assertTrue(store.entries().single().positive)
        repeat(3) { store.mark(a,Signal.LIKE); store.mark(a,Signal.GOING) }
        assertEquals(Signal.LIKE,store.entries().single().signal)
        assertTrue(book("different connection").entries().isEmpty())
        store.forget("test")
        store.mark(a,Signal.GOING)
        assertTrue(store.entries().isEmpty())
        store.mark(a,Signal.LESS)
        store.mark(a,Signal.GOING)
        assertEquals(Signal.LESS,store.entries().single().signal)
        val second = item("delayed")
        store.mark(second,Signal.LIKE)
        store.forget("delayed")
        store.mark(second,Signal.GOING)
        assertEquals(Signal.IGNORE,store.read("delayed")?.signal)
        store.mark(a,Signal.LIKE)
        assertTrue(store.entries().single().positive)
    }

    @Test fun legacyLinksStayWithTheFirstAuthenticatedScope() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val one = LegacySignals(ctx)
        assertTrue(one.snapshot("address+token-A") { throw java.io.IOException("journal busy") }.isEmpty())
        assertTrue(one.snapshot("address+token-B") { error("wrong owner") }.isEmpty())
        assertEquals(setOf("old"),one.snapshot("address+token-A") { setOf("old") })
        assertTrue(LegacySignals(ctx).snapshot("address+token-B") { error("must not rescan") }.isEmpty())
        assertEquals(setOf("old"),one.snapshot("address+token-A") { setOf("later") })
    }

    @Test fun failedLegacyReadCannotLearnAnotherCredentialsNewEvents() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val migration = LegacySignals(ctx)
        assertTrue(migration.snapshot("old") { throw java.io.IOException("busy") }.isEmpty())
        migration.beforeCalendarWrite("other")
        assertTrue(LegacySignals(ctx).snapshot("old") { setOf("other calendar event") }.isEmpty())
    }

    @Test fun explicitFeedbackChangesTheShortlistWithoutReorderingByScore() {
        val future = listOf(item("sun","摄影",start="08:00"),item("theory","交通规划"),item("heat","太阳能电池"),
            item("ai","信息检索"),item("structure","海洋探索"),item("geo","行星探索"))
        val store = book()
        fun picks() = interestPicks(future,now,LearnedInterests(store.entries())).map { it.first.str("lecture_id") }
        assertFalse("sun" in picks())
        store.mark(item("historic","纪实影像"),Signal.LIKE)
        assertEquals("sun",picks().first())
        store.mark(item("historic","纪实影像"),Signal.LESS)
        assertFalse("sun" in picks())
        store.mark(future[2],Signal.LESS)
        assertFalse("heat" in picks())
        assertTrue(LearnedInterests(store.entries()).affinity("风能","清洁能源").delta < 0)
    }

    @Test fun invalidAndCancelledSignalsNeverEnterTheProfile() {
        val store = book()
        store.mark(readOnlyLead(item("p")),Signal.LIKE)
        store.mark(item("c").put("event_status","cancelled"),Signal.GOING)
        store.mark(item(""),Signal.LESS)
        assertTrue(store.entries().isEmpty())
    }

    @Test fun keepDiscoveryRoomEvenAfterMarkingSeveralTalks() {
        val saved = listOf(item("a","音乐"),item("b","钢琴"),item("c","太阳能"),item("d","海洋探索"),item("e","科学史"))
        val store = book()
        saved.forEach { store.mark(it,Signal.LIKE) }
        val fresh = listOf(item("f","古典交响乐"),item("g","行星探索"))
        val picks = interestPicks(saved+fresh,now,LearnedInterests(store.entries()))
        assertEquals(5,picks.size)
        assertTrue(picks.map { it.first.str("lecture_id") }.containsAll(setOf("f","g")))
        assertEquals(2,picks.count { it.second.topic=="音乐" })
    }

    @Test fun sundayStartsWithTodayThenEarlierDaysNearestFirst() {
        val today = LocalDate.parse("2026-12-20")
        val rows = listOf(item("mon",day="2026-12-14"), item("friLate",day="2026-12-18",start="17:00"),
            item("notWeek",day="2026-12-09"), item("friEarly",day="2026-12-18",start="09:00"),
            item("sat",day="2026-12-19"), item("sun",day="2026-12-20",start="06:00"),
            item("pending",day="2026-12-20").put("verification","pending"), item("next"))
        assertEquals(listOf("sun","sat","friEarly","friLate","mon"),currentWeekRows(rows,today).map { it.str("lecture_id") })
        assertEquals(listOf("next"),currentWeekRows(rows,today.plusDays(1)).map { it.str("lecture_id") })
        assertEquals(listOf("friEarly","friLate","sat","sun","mon"),
            currentWeekRows(rows,today.minusDays(2)).map { it.str("lecture_id") })
        assertEquals(listOf("friEarly","friLate","sat","sun","mon"),
            currentWeekRows(rows,today.minusDays(3)).map { it.str("lecture_id") })
    }

    @Test fun weekOrderDoesNotDependOnCalendarYearOrOriginalPage() {
        val day = LocalDate.parse("2027-01-01")
        val list = listOf(item("m",day="2026-12-28"),item("z",day="2026-12-31"),
            item("a",day="2027-01-01",start=""),item("b",day="2027-01-01",start="16:00"),
            item("f",day="2027-01-03"),item("f",day="2027-01-03"),item("old",day="2026-12-27"),
            item("next",day="2027-01-04"),item("unknown").put("activity_date",JSONObject.NULL))
        assertEquals(listOf("b","a","f","z","m"),currentWeekRows(list.reversed(),day).map{it.str("lecture_id")})
        assertEquals(listOf("z","m"),currentWeekRows(list.take(2),day).map{it.str("lecture_id")})
    }

    @Test fun fullShortlistAlwaysIncludesARealOutsideTopicAndPreservesTimes() {
        val store = book()
        val favorites = listOf("清洁能源","信息检索","行星探索","海洋探索","城市交通","科学史","摄影")
            .mapIndexed { index, title -> item("known$index",title,start="14:00") }
        favorites.forEach { store.mark(it,Signal.LIKE) }
        val outside = item("jazz","钢琴独奏会",start="08:00")
        val rows = favorites + item("more","机器学习",start="09:00") + outside
        val picks = interestPicks(rows,now,LearnedInterests(store.entries()))
        assertEquals(5,picks.size)
        assertEquals("jazz",picks.single { it.second.discovery }.first.str("lecture_id"))
        assertEquals("换个领域 · 音乐",picks.first().second.heading)
        assertEquals(5,picks.map{it.first.str("lecture_id")}.distinct().size)
        assertTrue(picks.zipWithNext().all { it.first.first.str("start_time") <= it.second.first.str("start_time") })
        assertTrue(interestPicks(favorites,now,LearnedInterests(store.entries())).none { it.second.discovery })
    }

    @Test fun discoveryDoesNotReuseLikesDislikesOrIneligibleRows() {
        val store = book()
        store.mark(item("p","钢琴"),Signal.GOING)
        store.mark(item("n","小说"),Signal.LESS)
        val rows = listOf(item("n","小说"),item("similar","文学与诗歌"),item("related","交响乐"),
            item("old","艺术设计",day="2026-12-20",start="08:59"),item("future","城市更新",day="2027-01-19"),
            item("p","钢琴"),item("unknown","考古",day="2026-12-20",start=""),
            item("cancelled","医疗").put("event_status","cancelled"),readOnlyLead(item("unverified","历史")),
            item("outside","天体力学"))
        val picks = interestPicks(rows,now,LearnedInterests(store.entries()))
        assertEquals("outside",picks.single { it.second.discovery }.first.str("lecture_id"))
        assertEquals(setOf("outside","related","p"),picks.map{it.first.str("lecture_id")}.toSet())
        store.mark(rows.last(),Signal.LIKE)
        assertTrue(interestPicks(rows,now,LearnedInterests(store.entries())).none { it.second.discovery })
    }

    @Test fun discoveryRotatesByDayAndRemainsStableOnRefresh() {
        val choices = listOf(item("one","考古",day="2026-12-23"),item("two","钢琴",day="2026-12-23"))
        fun selected(items: List<JSONObject>,time:LocalDateTime) =
            interestPicks(items,time).single { it.second.discovery }.first.str("lecture_id")
        assertEquals(selected(choices,now),selected(choices.reversed(),now.plusHours(1)))
        assertNotEquals(selected(choices,now),selected(choices,now.plusDays(1)))
    }

    @Test fun singleWordLikesAndDislikesCannotFillTheOutsideSlot() {
        val store = book()
        store.mark(item("a","围棋"),Signal.LESS)
        store.mark(item("c","Biomineralization"),Signal.LIKE)
        val rows = listOf(item("b","围棋"),item("d","BIOMINERALIZATION"),item("e","古建筑"))
        val picks = interestPicks(rows,now,LearnedInterests(store.entries()))
        assertEquals("e",picks.single { it.second.discovery }.first.str("lecture_id"))
        assertTrue(picks.none { it.first.str("lecture_id")=="b" })
    }

    @Test fun unusedSeedCanOnlyBeDiscoveryWhenThereIsNoOtherOutsideOption() {
        val store = book()
        val saved = listOf("太阳能","信息检索","海洋探索","行星探索","城市交通").mapIndexed { i,t -> item("k$i",t) }
        saved.forEach { store.mark(it,Signal.LIKE) }
        val familiar = saved + item("x","太阳能电池") + item("y","行星探索")
        val choices = familiar + item("z","运动训练")
        val model = LearnedInterests(store.entries())
        assertEquals("z",interestPicks(choices,now,model).single { it.second.discovery }.first.str("lecture_id"))
        assertTrue(interestPicks(familiar,now,model).none { it.second.discovery })
        assertEquals("music",interestPicks(choices+item("music","交响乐"),now,model)
            .single { it.second.discovery }.first.str("lecture_id"))
        assertTrue(interestPicks(choices,now).none { it.second.discovery })
    }

    @Test fun pendingEvidenceCanVetoButNeverReplacePublishedTimes() {
        val current = listOf(item("x","出生队列",start="15:30"), item("keep"), item("cancel"))
        val observations = listOf(item("x","出生队列",start="16:00"),item("keep"),
            item("cancel").put("event_status","cancelled"),item("other"))
        assertEquals(setOf("x","cancel"),conflictingTimes(current,observations))
        assertEquals("15:30",current.first().str("start_time"))
    }

    private fun nodes(root:View):List<View> = listOf(root) + if(root is ViewGroup)
        (0 until root.childCount).flatMap{nodes(root.getChildAt(it))} else emptyList()

    @Test @Config(qualifiers="w360dp-h800dp")
    fun offlineTabsKeepUnverifiedNoticesOutAndReadSecondPage() {
        val ctx=androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store=RadarStore(ctx){javax.crypto.spec.SecretKeySpec(ByteArray(32){9},"AES")}
        val c=store.prepareConnection("https://local.test.ts.net","fixture")
        store.activateConnection(c)
        val today=LocalDate.now(ZoneId.of("Asia/Shanghai"))
        val week=windowRange("current_week",today)
        val month=windowRange("future_30d",today)
        fun cache(key:String,range:Pair<LocalDate,LocalDate>,items:List<JSONObject>,more:Boolean=false){
            store.putPage(c.value.storageKey,key,JSONObject().put("from",range.first.toString()).put("to_exclusive",range.second.toString())
                .put("refresh",JSONObject().put("valid_snapshot_at","2026-12-20T08:01:00+08:00")).put("items",JSONArray(items)).put("has_more",more).put("next_cursor",if(more)"second" else ""))
        }
        cache("lectures:current_week:",week,listOf(item("earlier","本周回顾",today.minusDays(1).toString()),
            item("old","过期",today.minusDays(8).toString())),true)
        cache("lectures:current_week:second",week,listOf(item("a","本周的课",today.toString())))
        cache("lectures:future_30d:",month,listOf(item("n","钢琴独奏会",today.plusDays(3).toString())),true)
        cache("lectures:future_30d:second",month,listOf(item("x","海洋探索",today.plusDays(2).toString())))
        val lead=item("old","12月9日的预告",today.minusDays(7).toString()).put("registration_url","https://example.invalid/register")
        store.putPage(c.value.storageKey,"pending:",JSONObject().put("items",JSONArray().put(lead)))
        val controller=Robolectric.buildActivity(MainActivity::class.java)
        val a=controller.get()
        a.checkConnection={_,_->StartupResult.ExistingVpn}
        controller.create()
        a.store=store
        a.api=RadarApi(store,{throw java.io.IOException("offline test")},{0L})
        a.showPage()
        controller.start().resume().visible()
        fun labels()=nodes(a.findViewById(android.R.id.content)).filterIsInstance<TextView>()
        fun await(name:String) {
            repeat(300) {
                Shadows.shadowOf(a.mainLooper).idle()
                if(labels().any{it.text==name})return
                Thread.sleep(10)
            }
            fail("Missing "+name+" in "+labels().map{it.text})
        }
        try {
            labels().first{it.text=="本周"}.performClick()
            await("本周的课")
            assertFalse(labels().any{it.text=="过期"})
            assertTrue(labels().any{it.text.startsWith("今天 · ")})
            val words = labels().map { it.text.toString() }
            if (today > week.first) {
                assertTrue(words.indexOf("本周的课") < words.indexOf("本周早些时候"))
                assertTrue(words.indexOf("本周早些时候") < words.indexOf("本周回顾"))
            } else assertFalse(words.contains("本周回顾"))
            labels().first{it.text=="查看全部待核验线索"}.performClick()
            assertEquals("pending",a.page.name)
            await("12月9日的预告")
            assertFalse(labels().any{it.text=="本周的课"})
            (labels().first{it.text=="12月9日的预告"}.parent as View).performClick()
            assertEquals("pendingDetail",a.page.name)
            assertTrue(labels().any{it.text=="待核验详情"})
            assertFalse(labels().any{it.text=="感兴趣" || it.text=="选入日历"})
            assertFalse(labels().any{it.text=="加入日历" || it.text=="打开报名链接"})
            a.viewed.clear()
            a.showPage()
            assertTrue(labels().any{it.text=="请重新选择待核验线索"})
            assertFalse(labels().any{it.text=="加入日历"})
            a.onBackPressed()
            a.onBackPressed()
            assertEquals("current_week",a.window)
            labels().first{it.text=="我可能感兴趣的"}.performClick()
            await("海洋探索")
            assertTrue(labels().any{it.text=="海洋科学"})
            assertTrue(labels().any{it.text=="换个领域 · 音乐"})
            assertTrue(labels().any{it.text=="钢琴独奏会"})
            assertFalse(labels().any{it.text=="查看全部待核验线索"})
            assertTrue(labels().any{it.text=="我可能感兴趣的" && it.isSelected})
            val book = PreferenceBook(ctx,c.value.storageKey)
            fun rateMusic() = labels().filterIsInstance<android.widget.CheckBox>().first {
                it.text == "感兴趣" && it.contentDescription.toString().contains("钢琴独奏会")
            }.performClick()
            rateMusic()
            assertTrue(book.read("n")!!.positive)
            await("换个领域 · 海洋科学")
            assertFalse(labels().any { it.text == "换个领域 · 音乐" })
            rateMusic()
            await("换个领域 · 音乐")
            assertTrue(book.entries().isEmpty())
            fun check(name:String) = labels().filterIsInstance<android.widget.CheckBox>().first { it.text==name }
            check("选入日历").performClick()
            assertEquals(setOf("x"),a.selected.keys)
            assertTrue(book.entries().isEmpty())
            check("选入日历").performClick()
            check("感兴趣").performClick()
            assertTrue(a.selected.isEmpty())
            assertFalse(check("选入日历").isChecked)
            assertEquals(Signal.LIKE,book.entries().single().signal)
            labels().first{it.text=="我的偏好"}.performClick()
            await("感兴趣 1 场   ·   少推荐 0 场")
            assertTrue(labels().any { it.text=="海洋科学" })
            labels().first { it.text=="撤回" }.performClick()
            await("感兴趣 0 场   ·   少推荐 0 场")
            a.onBackPressed()
            await("海洋探索")
            assertFalse(check("感兴趣").isChecked)
            (labels().first{it.text=="海洋探索"}.parent as View).performClick()
            await("少推荐这类")
            check("少推荐这类").performClick()
            assertEquals(Signal.LESS,book.entries().single().signal)
            assertFalse(check("感兴趣").isChecked)
            check("感兴趣").performClick()
            assertEquals(Signal.LIKE,book.entries().single().signal)
            assertFalse(check("少推荐这类").isChecked)
            a.onBackPressed()
            await("海洋探索")
            assertTrue(check("感兴趣").isChecked)
            labels().first{it.text=="下周"}.performClick()
            assertEquals("next_week",a.window)
        }finally{controller.pause().stop().destroy()}
    }
}
