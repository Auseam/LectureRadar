package io.github.auseam.lectureradar

import android.content.Context
import org.json.JSONObject
import java.util.Locale
import kotlin.math.sqrt

internal enum class Signal { LIKE, GOING, LESS, IGNORE }

internal data class Feedback(
    val id: String, val title: String, val topic: String, val signal: Signal, val calendar: Boolean
) {
    val positive get() = signal == Signal.LIKE || signal == Signal.GOING
    fun encode() = JSONObject().put("id", id).put("title", title).put("topic", topic)
        .put("signal", signal.name).put("calendar", calendar).toString()
    companion object {
        fun decode(raw: String?) = raw?.let {
            runCatching {
                val row = JSONObject(it)
                Feedback(row.getString("id"), row.getString("title"), row.getString("topic"),
                    Signal.valueOf(row.getString("signal")), row.getBoolean("calendar"))
            }.getOrNull()
        }
    }
}

internal fun JSONObject.canRate() = str("verification") == "verified" && str("lecture_id").isNotBlank() &&
    str("title").isNotBlank() && str("event_status") in setOf("announced", "rescheduled")

// Stored separately from both the server cache and calendar provider. One record per
// lecture in this connection. IGNORE prevents a later calendar scan undoing an opt-out.
internal class PreferenceBook(context: Context, scope: String) {
    private val data = context.applicationContext.getSharedPreferences("interests_v1_" + radarDigest(scope), Context.MODE_PRIVATE)
    private companion object { val lock = Any() }
    fun read(id: String) = Feedback.decode(data.getString(id, null))
    fun entries(): List<Feedback> = data.all.values.mapNotNull { Feedback.decode(it as? String) }
        .filterNot { it.signal == Signal.IGNORE }.sortedBy { it.id }

    fun forget(id: String) = synchronized(lock) {
        val old = read(id) ?: return@synchronized
        // Keep a title-free opt-out even for explicit likes. An in-flight
        // calendar write must not restore feedback withdrawn in the meantime.
        data.edit().putString(id, old.copy(title="", topic="", signal=Signal.IGNORE).encode()).apply()
    }

    fun mark(row: JSONObject, signal: Signal) {
        if (!row.canRate()) return
        save(row.str("lecture_id"), row.str("title"), subject(row), signal)
    }

    private fun save(id: String, title: String, topic: String, signal: Signal) = synchronized(lock) {
        if (id.isBlank() || title.isBlank()) return@synchronized
        val old = read(id)
        val updated = when {
            signal == Signal.IGNORE -> { forget(id); return@synchronized }
            signal == Signal.GOING && old != null -> old.copy(calendar=true)
            else -> Feedback(id, title.take(350), topic, signal, signal == Signal.GOING || old?.calendar == true)
        }
        if (old != updated) data.edit().putString(id, updated.encode()).apply()
    }
}

// Old calendar journals were keyed by server address only. Capture the set
// once on upgrade, before the app can start a second connection. Subsequent
// additions go straight to the book for their actual authenticated connection.
internal class LegacySignals(context: Context) {
    private val data = context.applicationContext.getSharedPreferences("interests_upgrade_v1", Context.MODE_PRIVATE)
    private companion object { val lock = Any() }

    // If another connection starts writing before a failed migration retries,
    // the shared address journal no longer represents the pre-upgrade set.
    fun beforeCalendarWrite(scope: String) = synchronized(lock) {
        if (!data.contains("ids") && scope != data.getString("owner", null))
            data.edit().putStringSet("ids", emptySet()).apply()
    }

    fun snapshot(scope: String?, confirmedIds: () -> Set<String>): Set<String> = synchronized(lock) {
        if (!data.contains("owner")) data.edit().putString("owner", scope.orEmpty()).apply()
        if (scope == null || scope != data.getString("owner", null)) return@synchronized emptySet()
        if (!data.contains("ids")) {
            // Retry a transient journal read on this connection's next launch.
            val ids = runCatching(confirmedIds).getOrNull() ?: return@synchronized emptySet()
            data.edit().putStringSet("ids", ids.toSet()).apply()
        }
        data.getStringSet("ids", emptySet()).orEmpty().toSet()
    }
}

// These topics are available only after a matching positive example. They do not
// expand the initial shortlist. Out-of-vocabulary subjects use lexical similarity.
private val discover = listOf(
    "音乐" to "室内乐|交响乐|乐团|民乐|钢琴|音乐|弦乐|歌剧|musical|orchestra|piano",
    "文学" to "文学|诗歌|小说|写作|古典诗|诗词|literature|poetry",
    "城市与建筑" to "建筑|城市规划|城市更新|城市设计|城市空间|urban planning|architecture",
    "艺术与设计" to "设计史|书法|绘画|美术|艺术展|策展|雕塑|艺术设计|painting|sculpture",
    "医学与健康" to "临床|医学|健康|出生队列|流行病学|疾病|疫苗|medical|clinical|epidemiolog",
    "地球科学" to "地震|地球物理|岩石|地质|各向异性介质|地球科学|geophysic|seismic",
    "数学" to "偏微分|随机过程|随机方程|概率论|代数几何|stochastic|parabolic equation|probability",
    "机器人" to "机器人|具身智能|robotics|humanoid",
    "历史" to "文明史|考古|历史|文物|博物馆|archaeolog|history of"
).map { it.first to Regex(it.second, RegexOption.IGNORE_CASE) }

internal fun discoverTopic(title: String) = discover.firstOrNull { it.second.containsMatchIn(title) }?.first.orEmpty()
private val token = Regex("""[\u4e00-\u9fff]{2,}|[a-z][a-z0-9]{2,}""")
private val noise = Regex("""^.{0,32}?(?:学术报告|学术讲座|专题讲座|论坛|大讲堂|系列讲座|讲坛)(?:[（(]第?.{0,8}?[）)]|[一二三四五六七八九十百〇零0-9第期]*)[：:]?|示例大学|研究生院|学术报告|学术讲座|系列讲座|讲座预告|学术沙龙|报告会|论坛|研讨会|讲座|研究进展|研究|及其|及应用|中的|面向|关于|基于|发展|探索|方法|技术|问题|理论|应用|专题|报告|学院|大学|前沿""")
private val stop = setOf("the","and","for","with","from","into","its","using","how","based","new","lecture","seminar","series","research","towards","approach","applications","university","school","campus","science","technology","report","forum","invited","talk","recent","advances")

private data class Vector(val topic: String, val features: Map<String, Double>)
private fun vector(title: String, topic: String): Vector {
    val features = mutableMapOf<String, Double>()
    val clean = title.take(350).lowercase(Locale.ROOT).replace(noise, " ")
    for (word in token.findAll(clean).map { it.value }) {
        if (word.first() in 'a'..'z') {
            if (word !in stop) features[word] = 1.5
        } else {
            word.windowed(2).forEach { features[it] = 1.0 }
            word.windowed(3).forEach { features[it] = 1.25 }
        }
    }
    // Balance the topic and title blocks regardless of length or language.
    val length = sqrt(features.values.sumOf { it * it }).coerceAtLeast(1.0)
    if (topic.isNotEmpty()) features["#"+topic] = length * 1.25
    val norm = sqrt(features.values.sumOf { it * it }).coerceAtLeast(1.0)
    return Vector(topic, features.mapValues { it.value / norm })
}

internal data class Affinity(val delta: Int, val similar: String, val outside: Boolean = true)

// Positive and negative centroids over unit vectors (Rocchio relevance feedback).
// Pseudo-counts shrink sparse signals. Rebuild from unique current choices on
// every new shortlist, so corrections and withdrawals leave no residual weight.
internal class LearnedInterests(entries: List<Feedback>) {
    private val examples = entries.filterNot { it.signal == Signal.IGNORE }.associateBy { it.id }
    private val likes = examples.values.count { it.positive }
    private val dislikes = examples.size - likes
    val hasLikes get() = likes > 0
    private val ratedTitles = examples.values.map { normalized(it.title) }.toSet()
    private fun normalized(title: String) = title.take(350).trim().lowercase(Locale.ROOT)
    private val positive = mutableMapOf<String, Double>()
    private val negative = mutableMapOf<String, Double>()
    init {
        for (entry in examples.values) {
            val centroid = if (entry.positive) positive else negative
            for ((key, value) in vector(entry.title, entry.topic).features)
                centroid[key] = (centroid[key] ?: 0.0) + value
        }
    }
    fun choice(id: String) = examples[id]?.signal

    fun affinity(title: String, topic: String): Affinity {
        if (examples.isEmpty()) return Affinity(0, "")
        val v = vector(title, topic)
        fun dot(center: Map<String, Double>) = v.features.entries.sumOf { (k,w) -> (center[k] ?: 0.0) * w }
        val plus = dot(positive)
        val minus = dot(negative)
        val delta = (160 * plus / (likes + 2) - 150 * minus / (dislikes + 3)).toInt()
        val common = v.features.keys.filter { (positive[it] ?: 0.0) > 0 }
        val sharedTerm = common.filterNot { it.startsWith("#") }.maxByOrNull { it.length }
        val related = when {
            delta <= 0 -> ""
            "#"+v.topic in common -> sharedTerm?.takeIf { it.length >= 2 && it !in v.topic } ?: v.topic
            common.size >= 2 && plus >= 0.10 -> common.maxBy { it.length }
            else -> ""
        }
        // Exploration must not be supplied by an old like, or by a subject
        // the user has explicitly asked to see less often. Check each centroid
        // independently: opposing feedback can cancel out in the net score.
        fun familiar(center: Map<String, Double>, overlap: Double): Boolean {
            if (v.topic.isNotEmpty() && center.containsKey("#"+v.topic)) return true
            return overlap >= 0.35 || (overlap >= 0.10 && v.features.keys.count { it in center } >= 2)
        }
        return Affinity(delta, related, normalized(title) !in ratedTitles && !familiar(positive, plus) && !familiar(negative, minus))
    }
}
