package io.github.auseam.lectureradar

import android.Manifest
import android.app.AlertDialog
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import java.util.Locale

internal fun MainActivity.settingsScreen() {
    val configured = store.connectionConfigured()
    body.addView(section("工作站连接"))
    body.space(4)
    connectionSettings(configured)

    if (configured) {
        body.settingsSection("刷新与同步")
        refreshSettings()
        body.settingsSection("日历与通知")
        calendarAndNotifications()
        body.settingsSection("离线资料")
        offlineSettings()
    }

    body.settingsSection("关于")
    body.addView(label("讲座雷达 0.1.0 · 服务协议 v1", 15f, R.color.muted))
    body.space(6)
    body.addView(textAction("使用帮助") {
        AlertDialog.Builder(this)
            .setTitle("使用讲座雷达")
            .setMessage("先启动自托管服务，再填入 HTTPS 地址与设备凭证。使用 Tailscale 时，请先在该应用中登录并允许 VPN。\n\n“刷新”会让工作站重新导入活动。“仅同步已有数据”只读取已有结果。离线时可查看缓存和已保存资料。\n\n选择已核讲座后可加入系统日历。信息冲突会保留旧记录，请核对公告并自行更新日历。每周结果在网络及系统后台条件允许时通知，也可在下次打开时补发。")
            .setPositiveButton("完成", null)
            .show()
    })
    body.space(20)
}

private fun MainActivity.connectionSettings(configured: Boolean) {
    val offered = store.connectionAddress().ifEmpty { BuildConfig.LECTURE_RADAR_DEFAULT_SERVER }
    val address = EditText(this).apply {
        id = View.generateViewId()
        hint = "https://radar.example.org"
        contentDescription = "私网服务地址"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        setSingleLine()
        imeOptions = EditorInfo.IME_ACTION_NEXT
        setText(offered)
        styleField()
    }
    val token = EditText(this).apply {
        id = View.generateViewId()
        hint = if (configured) "保留当前凭证" else "设备访问令牌"
        contentDescription = "设备凭证"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setSingleLine()
        imeOptions = EditorInfo.IME_ACTION_DONE
        isSaveEnabled = false
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        styleField()
    }
    address.nextFocusForwardId = token.id
    val addressGroup = settingsField("私网服务地址", address)
    val tokenGroup = settingsField("设备凭证", token)
    if (firstSetup && offered.isNotEmpty()) {
        addressGroup.visibility = View.GONE
        val editAddress = textAction("更改工作站地址") {}
        editAddress.setOnClickListener {
            addressGroup.visibility = View.VISIBLE
            editAddress.visibility = View.GONE
            address.requestFocus()
        }
        body.addView(tokenGroup)
        body.addView(editAddress)
        body.addView(addressGroup)
    } else {
        body.addView(addressGroup)
        body.space(14)
        body.addView(tokenGroup)
    }
    if (firstSetup) {
        if (offered.isNotEmpty()) token.requestFocus() else address.requestFocus()
    }
    body.space(16)
    body.addView(action("保存并验证连接", true) {
        val url = address.text.toString().trim()
        val secret = token.text.toString().trim()
        saveVerifiedConnection(url, secret.ifEmpty { null })
    })
    body.space(4)
    retryConnectionButton=textAction("重新连接工作站"){startWorkspaceConnection()}
    body.addView(retryConnectionButton)
    renderConnectionNotice()
    body.addView(textAction("打开 Tailscale") {
        val intent = packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
        if (intent == null) toast("未找到 Tailscale 应用") else startActivity(intent)
    })
}

private fun MainActivity.settingsField(name: String, field: EditText) = column().apply {
    addView(label(name, 14f, R.color.ink, true).apply { labelFor = field.id })
    space(6)
    addView(field)
}

private fun LinearLayout.settingsSection(title: String) {
    space(22)
    divider()
    space(8)
    addView(context.section(title))
    space(2)
}

private fun MainActivity.refreshSettings() {
    val schedule = column()
    body.addView(schedule)
    task({
        val response = runCatching { api.settings() }
        (response.getOrNull() ?: store.cached("settings")) to response.exceptionOrNull()
    }, { (value, error) ->
        if (value == null) {
            schedule.addView(label("工作站设置未缓存", 15f, R.color.muted))
            return@task
        }
        val days = arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        var weekday = value.optInt("weekday", 7).coerceIn(1, 7)
        var clock = value.str("time").ifEmpty { "10:00" }
        val enabled = settingsSwitch("每周自动采集", value.optBoolean("enabled"))
        schedule.addView(enabled)
        schedule.space(8)
        val dayControl = action(days[weekday - 1]) {}
        dayControl.contentDescription = "采集日期，${days[weekday - 1]}"
        dayControl.setOnClickListener {
            AlertDialog.Builder(this).setTitle("每周采集日期").setItems(days) { _, index ->
                weekday = index + 1
                dayControl.text = days[index]
                dayControl.contentDescription = "采集日期，${days[index]}"
            }.show()
        }
        val clockControl = action(clock) {}
        clockControl.contentDescription = "北京时间，$clock"
        clockControl.setOnClickListener {
            val parts = clock.split(':')
            TimePickerDialog(this, { _, hour, minute ->
                clock = String.format(Locale.ROOT, "%02d:%02d", hour, minute)
                clockControl.text = clock
                clockControl.contentDescription = "北京时间，$clock"
            }, parts[0].toInt(), parts[1].toInt(), true).show()
        }
        val whenRow = line().apply { gravity = Gravity.TOP }
        whenRow.flex(column().apply {
            addView(label("星期", 14f, R.color.muted))
            space(6)
            addView(dayControl)
        })
        whenRow.gap(12)
        whenRow.flex(column().apply {
            addView(label("北京时间", 14f, R.color.muted))
            space(6)
            addView(clockControl)
        })
        schedule.addView(whenRow)
        schedule.space(10)
        schedule.addView(action("保存到工作站") {
            task({ api.setSchedule(weekday, clock, enabled.isChecked, value.optInt("revision")) },
                { showPage(); status("已保存工作站周计划") })
        })
        if (error != null) {
            schedule.space(8)
            schedule.addView(label("当前显示缓存设置", 14f, R.color.warning).apply {
                background = shape(R.color.warning_surface, 8)
                pad(10, 7)
            })
        }
    })
    body.space(8)
    body.addView(textAction("仅同步已有数据") {
        status("正在同步到本机…")
        task({ RadarMaintenance.syncAndNotify(applicationContext) }, { status("本机同步完成") })
    })
    body.addView(textAction("本次采集状态") {
        task({ api.refreshStatus() }, { response ->
            val labels = mapOf("success" to "成功", "partial" to "部分完成", "failed" to "失败",
                "queued" to "排队中", "running" to "运行中")
            val rows = response.objects("source_status").map {
                it.str("source_id") + " · " + (labels[it.str("status")] ?: it.str("status"))
            }
            AlertDialog.Builder(this).setTitle(labels[response.str("status")] ?: "暂无采集状态")
                .setMessage(rows.joinToString("\n").ifEmpty { "有效快照 " + prettyTime(response.str("valid_snapshot_at")) })
                .setPositiveButton("完成", null).show()
        })
    })
}

private fun MainActivity.calendarAndNotifications() {
    val granted = calendarGranted()
    val calendarState = label(if (granted) "日历权限已授予" else "未授予日历权限", 15f, R.color.muted)
    body.addView(calendarState)
    if (granted) {
        task({
            val selected = calendar.selectedCalendar()
            calendar.writableCalendars().firstOrNull { it.identity == selected }?.displayName
        }, { name ->
            calendarState.text = if (name == null) "未选择可写目标日历" else "目标日历 · $name"
        })
    }
    body.space(8)
    body.addView(action("选择目标日历") { withCalendarPermission { chooseCalendar({ toast("已选择目标日历") }) } })
    body.space(8)
    calendarPreferenceControls()
    body.space(14)
    val notifyEnabled = getSystemService(NotificationManager::class.java).areNotificationsEnabled()
    body.addView(label(if (notifyEnabled) "系统通知已允许" else "系统通知未开启", 15f, R.color.muted))
    body.addView(textAction("每周结果通知") {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 732)
        } else {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
    })
}

private fun MainActivity.offlineSettings() {
    val usage = label("正在读取缓存用量…", 15f, R.color.muted)
    body.addView(usage)
    task({ store.cacheStats() }, { stats ->
        val pinned = Formatter.formatShortFileSize(this, stats.optLong("pinned_bytes"))
        val ordinary = Formatter.formatShortFileSize(this, stats.optLong("ordinary_bytes"))
        usage.text = "离线资料 $pinned · 普通缓存 $ordinary"
    })
    body.space(10)
    val currentLimit = store.cacheLimitBytes() / (1024 * 1024)
    body.addView(action("普通缓存上限 · $currentLimit MB") {
        val limits = listOf(64, 128, 256, 512, 1024)
        AlertDialog.Builder(this).setTitle("普通文件缓存上限")
            .setItems(limits.map { "$it MB" }.toTypedArray()) { _, index ->
                task({ store.setCacheLimitBytes(limits[index] * 1024L * 1024) }, { showPage() })
            }.show()
    })
    body.space(8)
    body.addView(settingsSwitch("文件下载仅使用非计费网络", !store.allowMeteredDownloads()).apply {
        setOnCheckedChangeListener { _, value -> store.setAllowMeteredDownloads(!value) }
    })
    body.addView(textAction("清理普通缓存") {
        confirm("清理普通缓存？", "将移除可重新下载的普通文件和缓存页面，已固定的离线资料与讲座同步目录将保留。", "清理") {
            task({ store.clearOrdinaryCache() }, { result ->
                showPage()
                toast("已清理 ${result.optInt("removed_files")} 个文件和 ${result.optInt("removed_pages")} 个页面")
            })
        }
    })
    body.space(8)
    body.addView(action("提交讲座链接或海报") {
        importId = java.util.UUID.randomUUID().toString()
        incomingShare = null
        open(Page("import"))
    })
}

private fun MainActivity.settingsSwitch(title: String, checked: Boolean) = Switch(this).apply {
    text = title
    textSize = 16f
    setTextColor(getColor(R.color.ink))
    minimumHeight = dp(48)
    switchPadding = dp(12)
    switchMinWidth = dp(48)
    showText = false
    splitTrack = false

    // OEM switch artwork can carry baked-in opacity, even when given an opaque tint.
    trackDrawable = GradientDrawable().apply {
        setColor(Color.WHITE)
        cornerRadius = dp(12).toFloat()
        setSize(dp(48), dp(24))
    }
    thumbDrawable = InsetDrawable(GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setSize(dp(20), dp(20))
        setColor(Color.WHITE)
    }, dp(2))
    val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
    trackTintList = ColorStateList(states, intArrayOf(getColor(R.color.accent), getColor(R.color.control_border)))
    thumbTintList = ColorStateList(states, intArrayOf(getColor(R.color.on_accent), getColor(R.color.card)))
    isChecked = checked
}
