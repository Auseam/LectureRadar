package io.github.auseam.lectureradar

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import org.json.JSONObject

internal const val INTERESTS = "interests"
internal data class Highlight(val topic: String, val why: String, val fromChoice: Boolean = false,
                              val discovery: Boolean = false) {
    val heading get() = if (discovery) "换个领域 · $topic" else topic
}
private class Topic(val priority: Int, words: String, topic: String, why: String) {
    val pattern = Regex(words, RegexOption.IGNORE_CASE)
    val highlight = Highlight(topic, why)
}

// Only use the public subject and abstract. Names and biographical side topics
// should never cause a talk to be selected. Nothing is sent to a profiling service.
private val topics = listOf(
    Topic(100, """太阳能|清洁能源|风能|储能|可再生能源|solar energy|renewable energy""",
        "清洁能源", "讲座涉及发电、储能或能源利用。"),
    Topic(98, """数字素养|信息检索|网络素养|数字教育|digital literacy""",
        "数字素养", "讲座涉及信息获取或数字技能。"),
    Topic(96, """海洋探索|深海|海岸|海洋生物|oceanography""",
        "海洋科学", "讲座涉及海洋环境或海洋生物。"),
    Topic(95, """行星探索|行星科学|空间探测|planetary science""",
        "空间科学", "讲座涉及行星或空间探测。"),
    Topic(94, """交通规划|城市交通|公交出行|transportation planning""",
        "公共交通", "讲座涉及交通规划或公共出行。"),
    Topic(92, """湿地|生态保护|生物多样性|biodiversity""",
        "生态保护", "讲座涉及生态系统与物种保护。"),
    Topic(88, """知识产权|法律常识|版权|intellectual property""",
        "法律", "讲座涉及法律实务和权利保护。"),
    Topic(85, """数据可视化|科学可视化|统计图表|data visualization""",
        "数据可视化", "讲座涉及图表与数据表达。"),
    Topic(80, """建筑节能|节能设计|绿色建筑|green building""",
        "绿色建筑", "讲座涉及建筑能耗与设计。"),
    Topic(78, """机器学习|神经网络|人工智能|machine learning""",
        "人工智能", "讲座涉及机器学习或人工智能应用。"),
    Topic(77, """科学史|科技史|科学传播|history of science""",
        "科学传播", "讲座涉及科学史或公众传播。"),
    Topic(75, """摄影|纪实影像|摄影展|photography""",
        "摄影", "讲座涉及摄影与影像表达。"),
    Topic(74, """运动训练|体育科技|运动生物力学|sports training""",
        "运动科学", "讲座涉及运动训练与体育科技。")
)

private fun defaultMatch(title: String) = topics.firstOrNull { it.pattern.containsMatchIn(title) }
internal fun titleTopic(title: String) = defaultMatch(title)?.highlight?.topic ?: discoverTopic(title)
internal fun subject(row: JSONObject): String = titleTopic(row.str("title")).ifEmpty {
    defaultMatch(row.str("announcement_summary").take(1200))?.highlight?.topic.orEmpty()
}

private data class Pick(val row: JSONObject, val at: LocalDateTime, val weight: Int, val note: Highlight,
                        val unexplored: Boolean = false)

internal fun datedRows(rows: List<JSONObject>, range: Pair<LocalDate, LocalDate>): List<JSONObject> =
    rows.filter { row ->
        val date = runCatching { LocalDate.parse(row.str("activity_date")) }.getOrNull()
        date != null && date >= range.first && date < range.second && row.str("verification") == "verified"
    }

// The current-week feed is a full calendar week. Keep today's entire
// schedule, followed by later days, then put yesterday first in the archive.
internal fun currentWeekRows(rows: List<JSONObject>, today: LocalDate): List<JSONObject> =
    datedRows(rows, windowRange("current_week", today)).sortedWith(
        compareBy<JSONObject> {
            val delta = LocalDate.parse(it.str("activity_date")).toEpochDay() - today.toEpochDay()
            if (delta >= 0) delta else 7L - delta
        }.thenBy { runCatching { LocalTime.parse(it.str("start_time")) }.getOrNull() ?: LocalTime.MAX }
         .thenBy { it.str("lecture_id") }
    ).distinctBy { it.str("lecture_id") }

// A pending observation can share an id with a still-published older time.
// It can veto a recommendation, never supply or modify the event itself.
internal fun conflictingTimes(rows: List<JSONObject>, pending: List<JSONObject>): Set<String> {
    val current = rows.associateBy { it.str("lecture_id") }
    return pending.mapNotNull { lead ->
        val id = lead.str("lecture_id")
        val row = current[id] ?: return@mapNotNull null
        id.takeIf { lead.str("event_status") == "cancelled" ||
            listOf("activity_date","start_time").any { key -> lead.str(key).isNotBlank() && lead.str(key) != row.str(key) } }
    }.toSet()
}

private val administrative = Regex("采购公告|物资采购|招标公告|招聘启事|录取公示|中标公告|遴选通知")

private fun discoveryNote(topic: String): Highlight {
    val why = when {
        topic == "音乐" -> "留意乐器、节奏和演奏方式怎样改变听感。"
        topic == "城市与建筑" -> "从日常走过的街道和建筑出发，看看空间怎样影响人的活动。"
        topic == "文学" -> "听听同一个故事换一种写法，会带来怎样不同的理解。"
        topic == "历史" -> "看看研究者怎样从零散的材料中还原一段历史。"
        topic == "医学与健康" -> "留意研究者怎样从人群或临床证据中判断健康问题。"
        topic == "地球科学" -> "看看研究者怎样从地表现象推断地下过程。"
        topic == "艺术与设计" -> "看看作品的材料、形式和观看方式怎样影响表达。"
        topic == "数学" -> "听听一个抽象问题可以怎样转化为更容易理解的例子。"
        topic == "机器人" -> "看看机器人怎样从感知环境走到实际行动。"
        else -> "这场的主题与常看的讲座不同，留给你试试新方向。"
    }
    return Highlight(topic.ifBlank { "新主题" }, why, discovery = true)
}

internal fun interestPicks(rows: List<JSONObject>, now: LocalDateTime): List<Pair<JSONObject, Highlight>> =
    interestPicks(rows, now, LearnedInterests(emptyList()))

internal fun interestPicks(rows: List<JSONObject>, now: LocalDateTime, model: LearnedInterests): List<Pair<JSONObject, Highlight>> {
    val range = windowRange("future_30d", now.toLocalDate())
    val candidates = datedRows(rows, range).mapNotNull { row ->
        if (row.str("event_status") !in setOf("announced","rescheduled") || row.str("lecture_id").isBlank()) return@mapNotNull null
        val day = LocalDate.parse(row.str("activity_date"))
        val start = runCatching { LocalTime.parse(row.str("start_time")) }.getOrNull()
        if (day == now.toLocalDate() && (start == null || start < now.toLocalTime())) return@mapNotNull null
        val title = row.str("title")
        val abstract = row.str("announcement_summary").take(1200)
        val signal = model.choice(row.str("lecture_id"))
        if (signal == Signal.LESS || title.isEmpty()) return@mapNotNull null
        val selected = signal == Signal.LIKE || signal == Signal.GOING
        val primary = defaultMatch(title)
        val match = primary ?: defaultMatch(abstract)
        val topic = subject(row)
        val affinity = model.affinity(title, topic)
        val at = day.atTime(start ?: LocalTime.MAX)
        if (!selected && match == null && affinity.similar.isBlank()) {
            if (!affinity.outside || administrative.containsMatchIn(title)) return@mapNotNull null
            return@mapNotNull Pick(row, at, 0, discoveryNote(topic))
        }
        val base = if (match == null) 72 else match.priority - (if (primary == null) 12 else 0)
        val weight = if (selected) 500 else base + affinity.delta
        if (affinity.delta < 0 && weight < 68) return@mapNotNull null
        val note = when {
            match != null -> match.highlight
            selected -> Highlight(topic.ifBlank { "已关注" }, if (signal == Signal.GOING) "你已将这场讲座加入过日历。" else "你标记了对这场讲座感兴趣。", fromChoice = true)
            else -> Highlight(topic.ifBlank { "相近主题" }, "与你关注过的讲座都涉及「" + affinity.similar + "」。")
        }
        val shown = if (match != null && !selected && affinity.similar.isNotEmpty())
            note.copy(why="你关注过「" + affinity.similar + "」。" + note.why) else note
        Pick(row, at, weight, shown, model.hasLikes && !selected && affinity.outside)
    }.sortedWith(compareByDescending<Pick> { it.weight }.thenBy { it.at }.thenBy { it.row.str("lecture_id") })
        .distinctBy { it.row.str("lecture_id") }
    // Reserve a hard slot before applying any personalization or top-K cap.
    // Hold the discovery stable during the day and rotate across days.
    val (outside, personal) = candidates.partition { it.note.discovery }
    // If the catalogue contains only seed topics, a topic unconnected to
    // actual likes or dislikes is still an opportunity for discovery.
    val options = outside.ifEmpty { personal.filter { it.unexplored } }
    val discovery = if (options.isEmpty()) null else options[now.dayOfYear % options.size]
    val (known, fresh) = personal.filterNot { it === discovery }
        .partition { model.choice(it.row.str("lecture_id")) != null }
    val result = mutableListOf<Pick>()
    fun offer(pick: Pick) {
        if (result.size < 5 && pick !in result && result.count { it.note.topic == pick.note.topic } < 2)
            result.add(pick)
    }
    discovery?.let { offer(it.copy(note = it.note.copy(discovery=true))) }
    known.distinctBy { it.note.topic }.take(3).forEach(::offer)
    fresh.forEach(::offer)
    known.forEach(::offer)
    return result.sortedWith(compareBy<Pick> { it.at }.thenBy { it.row.str("lecture_id") }).map { it.row to it.note }
}
