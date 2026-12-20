package io.github.auseam.lectureradar

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText

internal enum class UnknownEnd { Ask, Skip, Fixed }
internal data class PersonalCalendarOptions(val unknownEnd:UnknownEnd,val duration:Int,val reminder:Int?)

internal class CalendarPreferences(context:Context){
    private val prefs=context.applicationContext.getSharedPreferences("personal-calendar",Context.MODE_PRIVATE)
    fun read():PersonalCalendarOptions{
        val mode=UnknownEnd.entries.firstOrNull{it.name==prefs.getString("endMode",null)} ?: UnknownEnd.Ask
        val duration=prefs.getInt("duration",60).takeIf{it in 1..1440} ?: 60
        val reminder=prefs.getInt("reminder",-1).takeIf{it in 0..10080}
        return PersonalCalendarOptions(mode,duration,reminder)
    }
    fun saveDuration(mode:UnknownEnd,minutes:Int=read().duration){
        require(minutes in 1..1440)
        prefs.edit().putString("endMode",mode.name).putInt("duration",minutes).apply()
    }
    fun saveReminder(minutes:Int?){
        require(minutes==null || minutes in 0..10080)
        prefs.edit().putInt("reminder",minutes ?: -1).apply()
    }
}

internal fun MainActivity.calendarPreferenceControls(){
    val preferences=CalendarPreferences(this)
    val options=preferences.read()
    val endText=when(options.unknownEnd){
        UnknownEnd.Ask->"每次询问";UnknownEnd.Skip->"跳过该场";UnknownEnd.Fixed->"个人预留 "+options.duration+" 分钟"
    }
    body.addView(action("结束时间未知 · $endText"){
        AlertDialog.Builder(this).setTitle("公告未给结束时间").setItems(arrayOf("每次询问","跳过该场","设置个人预留时长")){_,choice->
            when(choice){
                0->{preferences.saveDuration(UnknownEnd.Ask);showPage()}
                1->{preferences.saveDuration(UnknownEnd.Skip);showPage()}
                else->calendarNumber("个人预留时长（分钟）",options.duration,1..1440){
                    preferences.saveDuration(UnknownEnd.Fixed,it);showPage()
                }
            }
        }.setNegativeButton("返回",null).show()
    })
    val reminderText=when(options.reminder){null->"由系统日历决定";0->"活动开始时";else->"提前 "+options.reminder+" 分钟"}
    body.space(6)
    body.addView(action("新日程提醒 · $reminderText"){
        AlertDialog.Builder(this).setTitle("新加入日程的提醒").setItems(arrayOf("由系统日历决定","活动开始时","自定义提前分钟数")){_,choice->
            when(choice){
                0->{preferences.saveReminder(null);showPage()}
                1->{preferences.saveReminder(0);showPage()}
                else->calendarNumber("提前多少分钟提醒",options.reminder?.takeIf{it>0} ?: 15,1..10080){
                    preferences.saveReminder(it);showPage()
                }
            }
        }.setNegativeButton("返回",null).show()
    })
}

private fun MainActivity.calendarNumber(title:String,current:Int,range:IntRange,save:(Int)->Unit){
    val field=EditText(this).apply{
        inputType=InputType.TYPE_CLASS_NUMBER;setSingleLine();setText(current.toString());selectAll()
        contentDescription=title
    }
    val dialog=AlertDialog.Builder(this).setTitle(title).setView(field)
        .setPositiveButton("保存",null).setNegativeButton("返回",null).create()
    dialog.setOnShowListener{
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener{
            val value=field.text.toString().toIntOrNull()
            if(value==null || value !in range)field.error="请输入 "+range.first+" 至 "+range.last+" 分钟"
            else{dialog.dismiss();save(value)}
        }
    }
    dialog.show()
}
