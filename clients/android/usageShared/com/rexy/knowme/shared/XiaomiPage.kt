package com.rexy.knowme.shared

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/** Xiaomi's displayed resolution is minutes. A missing row is not evidence of zero use. */
internal data class Today(val totalMin: Int, val wechatMin: Int?, val douyinMin: Int?)

internal object XiaomiPage {
    const val PACKAGE = "com.xiaomi.misettings"
    const val ACTION = "com.xiaomi.misettings.screentime.detail"
    const val TITLE = "今日屏幕使用时长"
    const val RANKING = "今日应用使用情况"
    data class Label(val text: String, val top: Int, val bottom: Int, val left: Int) {
        val center get() = (top + bottom) / 2
    }
    private val format = Regex("""(?:(\d{1,2})小时)?(?:(\d{1,4})分(?:钟)?)?""")
    fun minutes(text: String): Int? {
        val value = text.filterNot(Char::isWhitespace)
        if (value.isEmpty()) return null
        val match = format.matchEntire(value) ?: return null
        val h = match.groupValues[1].toIntOrNull()
        val m = match.groupValues[2].toIntOrNull() ?: 0
        if (h != null && m > 59) return null
        return ((h ?: 0) * 60 + m).takeIf { it <= 1440 }
    }

    fun parse(labels: List<Label>): Today? {
        val header = labels.firstOrNull { it.text == TITLE } ?: return null
        val ranking = labels.firstOrNull { it.text == RANKING && it.top > header.center } ?: return null
        // Do not mistake the chart's axis, yesterday's delta, or another row for the total.
        val next = labels.asSequence().filter { it.center > header.bottom && it.bottom <= ranking.top }
            .minByOrNull { it.center } ?: return null
        val total = minutes(next.text) ?: return null
        fun app(name: String): Int? {
            val row = labels.firstOrNull { it.text == name && it.top >= ranking.bottom } ?: return null
            return labels.filter { it.left > row.left && it.center in row.top..row.bottom }
                .mapNotNull { minutes(it.text) }.distinct().singleOrNull()?.takeIf { it <= total }
        }
        return Today(total, app("微信"), app("抖音"))
    }

    fun read(root: AccessibilityNodeInfo): Today? {
        try {
            if (root.packageName?.toString() != PACKAGE) return null
            return parse(collectLabels(root))
        } finally { release(root) }
    }

    @Suppress("DEPRECATION")
    private fun release(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < 33) node.recycle()
    }

    /** Inspect visible labels of the Xiaomi settings app only. Never persist text or traverse other apps. */
    private fun collectLabels(root: AccessibilityNodeInfo): List<XiaomiPage.Label> {
        val labels = ArrayList<XiaomiPage.Label>()
        var visited = 0
        val box = Rect()
        fun collect(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 32 || ++visited > 350 || node.packageName?.toString() != XiaomiPage.PACKAGE) return
            if (node.isVisibleToUser && !node.isPassword && !node.isEditable) {
                val value = (node.text ?: node.contentDescription)?.toString()?.trim().orEmpty()
                if (value.isNotEmpty() && value.length < 35) {
                    node.getBoundsInScreen(box)
                    if (!box.isEmpty) labels.add(XiaomiPage.Label(value, box.top, box.bottom, box.left))
                }
            }
            for (i in 0 until node.childCount) {
                if (visited >= 350) break
                val child = node.getChild(i) ?: continue
                try { collect(child, depth + 1) } finally { release(child) }
            }
        }
        collect(root, 0)
        return labels
    }
}
