package com.rexy.knowme.ui

import android.app.DatePickerDialog
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.rexy.knowme.data.MobileApi
import org.json.JSONObject
import java.time.LocalDate

/** Unsaved notes stay on this phone. A newer server revision requires an explicit merge. */
@Suppress("SetTextI18n")
internal class Diary(private val c: Context, private val api: MobileApi) {
    private val drafts = c.getSharedPreferences("diary_drafts", Context.MODE_PRIVATE)
    private var generation = 0

    fun show(host: LinearLayout, day: LocalDate, at: Long? = null): Unit = with(c) {
        val stamp = ++generation
        host.removeAllViews()
        // A note written before pairing belongs to this device. Offer it for review
        // on first connection but never save it to the server automatically.
        val id = if (api.life) "${api.origin}:$day" else "local:$day"
        val key = "draft:$id"
        val offlineKey = "draft:local:$day"
        if (api.life && !drafts.contains(key) && drafts.contains(offlineKey)) {
            drafts.edit().putString(key,drafts.getString(offlineKey,"")).remove(offlineKey).apply()
        }
        var base = drafts.getString("base:$id",null)
        var original = ""
        var current = ""
        var loading = api.life
        var auto = ""
        val status = label(if (loading) "读取同步日记…" else "仅本机草稿 · 同步请检查服务器连接",14,subtle)
        val editor = EditText(c).apply {
            minLines = 6
            gravity = Gravity.TOP or Gravity.START
            background = surface(fog,14)
            isSaveEnabled = false
            setPadding(dp(12),dp(12),dp(12),dp(12))
            setTextColor(ink)
            setHintTextColor(subtle)
            textSize = 16f
            hint = "今天有什么值得记住？"
            setText(drafts.getString(key,""))
            setSelection(length())
        }
        val conflict = panel().apply { isVisible = false }
        val summary = label("",14,subtle).apply { setTextIsSelectable(true) }
        fun persist() {
            drafts.edit().putString(key,editor.text.toString()).putString("base:$id",base).apply()
        }
        fun add(text: String) {
            if (editor.length()>0 && !editor.text.endsWith("\n")) editor.append("\n")
            editor.append(text)
            editor.setSelection(editor.length())
        }
        var setting = false
        editor.doAfterTextChanged {
            if (!setting) {
                persist()
                status.text = if (conflict.isVisible) "两份日记有差异，请先核对" else "草稿已保存在手机"
            }
        }
        fun accept(text: String, revision: String) {
            base = revision
            setting = true
            editor.setText(text)
            editor.setSelection(text.length)
            setting = false
            conflict.isVisible = false
            if (text == original) {
                drafts.edit().remove(key).remove("base:$id").apply()
                status.text = "已与电脑同步"
            } else {
                persist()
                status.text = "已恢复草稿，确认后点保存"
            }
        }
        fun renderSummary(data: JSONObject) {
            auto = data.optString("auto_block").lineSequence()
                .filterNot { it.startsWith("<!--") }.joinToString("\n").trim()
            summary.text = auto.ifBlank { "暂无自动摘要" }
        }
        fun renderEntry(data: JSONObject) {
            current = data.getString("revision")
            original = data.optString("handwritten")
            renderSummary(data)
            val local = editor.text.toString()
            if (!drafts.contains(key) || local == original) accept(original,current)
            else if (base == current || (base == null && original.isEmpty())) accept(local,current)
            else {
                status.text = "两份日记有差异，请先核对。未覆盖任何内容。"
                conflict.removeAllViews()
                conflict.isVisible = true
                conflict.put(label("电脑上的版本",16,amber,true))
                conflict.put(label(original.ifBlank { "为空" }).apply { setTextIsSelectable(true) },8)
                conflict.put(action("在电脑版本后追加手机草稿") {
                    accept(listOf(original,editor.text.toString()).filter { it.isNotBlank() }.joinToString("\n\n"),current)
                },10)
                conflict.put(action("我已核对，使用上方编辑框内容") { accept(editor.text.toString(),current) },6)
            }
        }

        host.put(row().apply {
            put(action("上一日") { show(host,day.minusDays(1)) },width=0,weight=1f)
            put(action(day.toString()) {
                DatePickerDialog(c,{ _,y,m,d -> show(host,LocalDate.of(y,m+1,d)) },
                    day.year,day.monthValue-1,day.dayOfMonth).apply {
                    datePicker.maxDate = System.currentTimeMillis()
                }.show()
            },width=0,weight=1.6f,gap=6)
            put(action("下一日") { show(host,day.plusDays(1)) }.apply { isEnabled=day<LocalDate.now() },
                width=0,weight=1f,gap=6)
        })
        // A cached copy is a read-only preview, never the revision used for writing.
        val preview = panel().apply { isVisible = false }
        host.put(preview,12)
        val save = action("保存到同步日记") {
            if (loading || conflict.isVisible || current.isEmpty()) {
                status.text = "请先读取最新日记并核对草稿"
                return@action
            }
            loading = true
            val value = editor.text.toString()
            persist()
            status.text = "正在保存…"
            api.post("journal/$day",JSONObject().put("expected_revision",current).put("handwritten",value)) { response,error ->
                if (stamp != generation) return@post
                loading = false
                if (response == null || response.optString("revision").isEmpty()) {
                    status.text = (error ?: "保存未确认") + " · 草稿仍在手机"
                    return@post
                }
                original = response.optString("handwritten",value)
                current = response.getString("revision")
                accept(if(editor.text.toString() == value) original else editor.text.toString(),current)
            }
        }.apply { tone(jade,Color.WHITE); isVisible=api.life }
        host.put(panel().apply {
            put(label("随手记",18,ink,true))
            put(status,6)
            put(editor,10)
            put(row().apply {
                put(action("心情") {
                    val moods = arrayOf("开心","平静","疲惫","低落","期待")
                    android.app.AlertDialog.Builder(c).setTitle("记录心情").setItems(moods) { _,i -> add("心情 · ${moods[i]} ") }.show()
                },width=0,weight=1f)
                put(action("标签") { editor.append(" #"); editor.requestFocus() },width=0,weight=1f,gap=5)
                put(action("时间段") {
                    val t = java.time.LocalTime.now()
                    android.app.TimePickerDialog(c,{ _,h,m ->
                        android.app.TimePickerDialog(c,{ _,endH,endM ->
                            add("%02d:%02d–%02d:%02d  ".format(h,m,endH,endM))
                        },h,m,true).apply { setTitle("结束时间") }.show()
                    },t.hour,t.minute,true).apply { setTitle("开始时间") }.show()
                },width=0,weight=1f,gap=5)
            },8)
            put(save,10)
            put(action("重新读取并核对") { show(host,day) }.apply { isVisible=api.life },6)
            put(label("电脑端在「日记 → 手机同步日记」查看。保存前仅留在本机。",13,subtle),8)
        },12)
        host.put(conflict,10)
        if (api.life) {
            host.put(panel().apply {
                put(label("当天自动摘要",17,ink,true))
                put(action("将摘要加入草稿") {
                    if (auto.isNotBlank() && !editor.text.contains(auto)) add(auto)
                },8)
                put(summary,10)
            },12)
            var pendingTime = at
            api.observe("journal/$day", force = true) { read ->
                if (generation != stamp) return@observe
                loading = read.refreshing
                val response = read.data
                preview.isVisible = false
                preview.removeAllViews()
                when {
                    response == null || response.optString("revision").isBlank() -> {
                        summary.text = ""
                        auto = ""
                        status.text = read.error ?: "未取得版本，暂时只保存手机草稿"
                    }
                    read.cached || read.refreshing || read.error != null -> {
                        renderSummary(response)
                        preview.isVisible = true
                        preview.put(label("同步日记 · 本机副本",16,ink,true))
                        preview.put(label("上次读取 " + clock(read.checkedMs,"M/d HH:mm") +
                            if (read.refreshing) " · 正在更新…" else " · 暂未更新",13,subtle),4)
                        preview.put(label(response.optString("handwritten").ifBlank { "暂无手写内容" })
                            .apply { setTextIsSelectable(true) },8)
                        status.text = if (read.refreshing) "正在核对同步版本…" else "仅保存本机草稿 · 联网后请重新读取并核对"
                    }
                    else -> renderEntry(response)
                }
                if (!loading) {
                    pendingTime?.let { add("${clock(it)}  ") }
                    pendingTime = null
                }
            }
        } else if (at != null) add("${clock(at)}  ")
        Unit
    }
}
