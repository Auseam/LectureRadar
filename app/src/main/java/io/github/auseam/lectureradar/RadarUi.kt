package io.github.auseam.lectureradar

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Layout
import android.view.Gravity
import android.view.View
import android.widget.*
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

internal fun JSONObject.str(key: String): String =
    if (isNull(key)) "" else optString(key).trim()
internal fun JSONObject.objects(key: String): List<JSONObject> {
    val array = optJSONArray(key) ?: return emptyList()
    return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
}
internal fun Context.dp(size: Int) = (resources.displayMetrics.density * size).roundToInt()
internal fun Context.shape(color: Int, radius: Int, border: Boolean = false,
                           edge: Int = R.color.border, edgeWidth: Int = 1) =
    GradientDrawable().apply {
        setColor(getColor(color))
        cornerRadius = dp(radius).toFloat()
        if (border) setStroke(dp(edgeWidth), getColor(edge))
    }
internal fun Context.touch(color: Int, radius: Int = 10, border: Boolean = false) =
    RippleDrawable(ColorStateList.valueOf(getColor(R.color.accent) and 0x00ffffff or 0x22000000),
        StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled),shape(R.color.surface,radius,true,R.color.border))
            val focusEdge=if(color==R.color.accent)R.color.on_accent else R.color.focus
            addState(intArrayOf(android.R.attr.state_focused),shape(color,radius,true,focusEdge,2))
            addState(intArrayOf(),shape(color,radius,border,R.color.control_border))
        },null)
internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
internal fun Context.line() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
internal fun View.pad(x: Int, y: Int = x) = setPadding(context.dp(x), context.dp(y), context.dp(x), context.dp(y))
internal fun LinearLayout.space(height: Int) = addView(Space(context), -1, context.dp(height))
internal fun LinearLayout.divider() = addView(View(context).apply { setBackgroundColor(context.getColor(R.color.border)) },-1,context.dp(1))
internal fun Context.label(value: String, size: Float, color: Int = R.color.ink, bold: Boolean = false) =
    TextView(this).apply {
        text = value
        textSize = size
        setTextColor(getColor(color))
        typeface=Typeface.create(if(bold)"sans-serif-medium" else "sans-serif",Typeface.NORMAL)
        if(android.os.Build.VERSION.SDK_INT>=29){
            breakStrategy=android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
        }
        hyphenationFrequency=Layout.HYPHENATION_FREQUENCY_NONE
        setLineSpacing(dp(if(size>=17f)2 else 1).toFloat(), 1f)
    }
internal fun Context.action(value: String, filled: Boolean = false, onClick: () -> Unit) =
    label(value, 15f, if (filled) R.color.on_accent else R.color.ink, true).apply {
        background = touch(if (filled) R.color.accent else R.color.card, 9,!filled)
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled),intArrayOf()),
            intArrayOf(getColor(R.color.muted),getColor(if(filled)R.color.on_accent else R.color.ink))))
        gravity = Gravity.CENTER; minHeight = dp(48); pad(12, 6)
        isFocusable = true; setOnClickListener { onClick() }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info); info.className = Button::class.java.name
            }
        }
    }
internal fun Context.textAction(value:String,onClick:()->Unit)=action(value,onClick=onClick).apply {
    background=touch(R.color.surface,8)
    gravity=Gravity.CENTER_VERTICAL or Gravity.START
    setTextColor(context.getColor(R.color.ink))
    pad(4,4)
}
internal fun EditText.styleField(){
    val ctx=context
    setTextColor(ctx.getColor(R.color.ink))
    setHintTextColor(ctx.getColor(R.color.muted))
    backgroundTintList=null
    background=StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused),ctx.shape(R.color.card,9,true,R.color.focus,2))
        addState(intArrayOf(),ctx.shape(R.color.card,9,true,R.color.control_border))
    }
    minimumHeight=ctx.dp(48)
    setPaddingRelative(ctx.dp(13),ctx.dp(9),ctx.dp(13),ctx.dp(9))
}
internal fun Context.icon(res: Int, name: String, onClick: () -> Unit) =
    ImageButton(this).apply {
        setImageResource(res); imageTintList = ColorStateList.valueOf(getColor(R.color.ink)); pad(13)
        background = touch(R.color.surface, 16); contentDescription = name
        setOnClickListener { onClick() }
    }
internal fun LinearLayout.flex(view: View) = addView(view, LinearLayout.LayoutParams(0, -2, 1f))
internal fun LinearLayout.gap(width: Int) = addView(Space(context), context.dp(width), 1)
internal fun Context.section(value: String) = label(value, 19f, R.color.ink, true).apply {
    setPaddingRelative(0,dp(10),0,dp(8))
    markHeading()
}
internal fun View.markHeading(){androidx.core.view.ViewCompat.setAccessibilityHeading(this,true)}
internal fun Context.detailLine(label: String, value: String) = column().apply {
    addView(label(label,13f,R.color.muted,true))
    space(3)
    addView(label(value, 17f))
    space(12)
    divider()
    space(12)
}
internal fun chineseDate(value: String): String = runCatching {
    LocalDate.parse(value).format(DateTimeFormatter.ofPattern("M月d日  EEEE", Locale.SIMPLIFIED_CHINESE))
}.getOrDefault(value)
internal fun prettyTime(str:String):String = runCatching {
    java.time.OffsetDateTime.parse(str).atZoneSameInstant(java.time.ZoneId.of("Asia/Shanghai"))
        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm",Locale.ROOT))
}.getOrElse {str.take(16).replace('T',' ').ifBlank{"暂无记录"}}
internal fun Activity.toast(message: String) = Toast.makeText(this,message,Toast.LENGTH_LONG).show()
