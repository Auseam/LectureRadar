package io.github.auseam.lectureradar

import android.content.res.ColorStateList
import android.view.Gravity
import android.widget.CheckBox
import android.widget.LinearLayout
import org.json.JSONObject

private fun MainActivity.choice(caption: String, title: String) = CheckBox(this).apply {
    text = caption
    textSize = 15f
    contentDescription = caption + "，" + title
    minHeight = dp(48)
    gravity = Gravity.CENTER_VERTICAL
    setPaddingRelative(dp(5), dp(4), dp(4), dp(4))
    background = touch(R.color.card, 8)
    val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
    buttonTintList = ColorStateList(states, intArrayOf(getColor(R.color.accent), getColor(R.color.control_border)))
    setTextColor(ColorStateList(states, intArrayOf(getColor(R.color.accent), getColor(R.color.ink))))
}

// The interest control commits immediately. The calendar checkbox is only a
// selection, and goes through the existing explicit batch confirmation flow.
internal fun MainActivity.feedbackRow(row: JSONObject, detail: Boolean, canSelect: Boolean, changed: () -> Unit = {}): LinearLayout? {
    if (!row.canRate()) return null
    val scope = sessionScope ?: return null
    val book = PreferenceBook(this, scope)
    val id = row.str("lecture_id")
    val title = row.str("title")
    val like = choice("感兴趣", title)
    val less = choice("少推荐这类", title)
    fun refresh() {
        val record = book.read(id)
        like.isChecked = record?.positive == true
        less.isChecked = record?.signal == Signal.LESS
    }
    fun change(signal: Signal, checked: Boolean) {
        if (scope != sessionScope || !sessionCurrent()) return
        if (checked) book.mark(row, signal) else book.forget(id)
        refresh()
        changed()
    }
    refresh()
    like.setOnClickListener { change(Signal.LIKE, like.isChecked) }
    less.setOnClickListener { change(Signal.LESS, less.isChecked) }
    val actions = line().apply {
        background = shape(R.color.card, 9)
        pad(9, 2)
        flex(like)
        gap(4)
    }
    when {
        detail -> actions.flex(less)
        id in added -> actions.flex(label("已关联日历", 14f, R.color.accent, true).apply {
            gravity = Gravity.CENTER_VERTICAL
            pad(8, 4)
        })
        canSelect -> {
            val box = choice("选入日历", title).apply {
                isChecked = id in selected
                setOnClickListener {
                    if (scope == sessionScope && sessionCurrent()) {
                        if (isChecked) selected[id] = row else selected.remove(id)
                        selectedBar()
                    }
                }
            }
            actions.flex(box)
        }
        else -> actions.flex(less)
    }
    return actions
}

internal fun MainActivity.preferencesScreen() {
    if (setupNeeded()) return
    val scope = sessionScope ?: return
    val book = PreferenceBook(this, scope)
    task({ book.entries() }, { entries ->
        val likes = entries.count { it.positive }
        val reduced = entries.size - likes
        body.addView(label("感兴趣 $likes 场   ·   少推荐 $reduced 场", 19f, R.color.ink, true))
        body.space(6)
        body.addView(label("只在本机学习。加入日历也算感兴趣，同一场只计一次。撤回不会改动日历。", 14f, R.color.muted))
        body.space(16)
        if (entries.isEmpty()) {
            body.addView(label("勾选讲座下方的「感兴趣」，这里就会显示你关注的主题。", 16f))
            return@task
        }
        val groups = entries.groupBy { it.topic.ifEmpty { "其他主题" } }.toList()
            .sortedWith(compareByDescending<Pair<String,List<Feedback>>> { it.second.count { f -> f.positive } }
                .thenByDescending { it.second.size }.thenBy { it.first })
        val summary = column().apply {
            background = shape(R.color.card, 10, true)
            pad(13, 6)
        }
        for ((subject, examples) in groups) {
            val count = examples.count { it.positive }
            val negative = examples.size - count
            val caption = listOfNotNull(if (count > 0) "感兴趣 $count" else null,
                if (negative > 0) "少推荐 $negative" else null).joinToString("  ·  ")
            summary.addView(line().apply {
                pad(0, 9)
                flex(label(subject, 16f, R.color.ink, true))
                gap(6)
                flex(label(caption, 14f, if (count > 0) R.color.accent else R.color.muted).apply { gravity = Gravity.END })
            })
        }
        body.addView(summary)
        body.space(20)
        body.addView(section("反馈记录"))
        val all = groups.flatMap { it.second }
        fun appendPage(start: Int) {
            for (record in all.drop(start).take(20)) {
                val info = when (record.signal) {
                    Signal.GOING -> "加入过日历"
                    Signal.LESS -> "少推荐这类"
                    else -> "感兴趣"
                }
                val row = line()
                row.flex(column().apply {
                    pad(0, 10)
                    addView(label(record.title, 16f))
                    space(3)
                    addView(label(info, 14f, R.color.muted))
                })
                row.gap(9)
                row.addView(textAction("撤回") {
                    if (scope == sessionScope && sessionCurrent()) {
                        book.forget(record.id)
                        showPage()
                    }
                }.apply {
                    minWidth = dp(52)
                    gravity = Gravity.CENTER
                    setTextColor(getColor(R.color.accent))
                    contentDescription = "撤回" + info + "，" + record.title
                })
                body.addView(row)
                body.divider()
            }
            if (start + 20 < all.size) {
                val more = action("更多记录") {}
                more.setOnClickListener {
                    body.removeView(more)
                    appendPage(start + 20)
                }
                body.addView(more)
            }
        }
        appendPage(0)
    })
}
