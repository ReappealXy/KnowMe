package com.rexy.knowme.collector

import com.rexy.knowme.collector.UsageTimeline.Gap
import com.rexy.knowme.collector.UsageTimeline.Scan
import com.rexy.knowme.collector.UsageTimeline.Span

/** A window event cannot distinguish a cloned package from its main instance.
 * Give Android's foreground timeline priority, including across upload boundaries. */
internal object UsageSupplement {
    const val WECHAT = "com.tencent.mm"
    const val DOUYIN = "com.ss.android.ugc.aweme"
    const val REAR = "com.xiaomi.subscreencenter"
    fun supports(pkg: String?) = pkg == WECHAT || pkg == DOUYIN

    fun merge(base: Scan, extra: List<Span>, from: Long, until: Long, gaps: List<Gap>): Scan {
        if (extra.isEmpty() || until <= from) return base
        val occupied = (base.spans.map { Gap(it.start, it.end) } + gaps).sortedBy { it.start }
        val added = mutableListOf<Span>()
        var floor = from
        var idx = 0
        for (s in extra.sortedBy { it.start }) {
            if (!supports(s.pkg) || s.end <= floor || s.start >= until) continue
            var pos = maxOf(floor, s.start)
            val end = minOf(until, s.end)
            if (pos >= end) continue
            while (idx < occupied.size && occupied[idx].end <= pos) idx++
            var i = idx
            while (i < occupied.size && occupied[i].start < end) {
                val block = occupied[i++]
                if (block.start > pos) added.add(Span(s.pkg, pos, block.start))
                pos = maxOf(pos, block.end)
                if (pos >= end) break
            }
            if (pos < end) added.add(Span(s.pkg, pos, end))
            floor = end
        }
        if (added.isEmpty()) return base
        return Scan((base.spans + added).sortedBy { it.start }, base.cursor,
            added.sumOf { it.end - it.start })
    }
}

/** A foreground visit is renewed only while the screen stays interactive and the
 * window still has focus. An interrupted process never extends its last window. */
internal class WindowVisits {
    var active: String? = null
        private set
    private var window: Int? = null
    private var start = 0L
    private var watermark = 0L

    fun window(pkg: String?, at: Long, id: Int?, focused: Int?, display: Int): Span? {
        if (display > 0 || pkg == UsageSupplement.REAR || at < watermark) return null
        if (window != null && window == focused && id != window) return null
        if (id != null && focused != null && id != focused && active == null) return null
        val next = pkg?.takeIf(UsageSupplement::supports)
        if (next != null && active == next) {
            window = id ?: window
            watermark = at
            return null
        }
        val result = close(at)
        if (next != null) {
            start = at
            active = next
            window = id
        }
        return result
    }

    fun checkpoint(now: Long, focused: Int?): Span? {
        if (active == null) return null
        if (window == null || focused != window || now < start || now - start > 45_000L)
            return close(now.coerceAtMost(start + 15_000L))
        val span = pending(now)
        if (span != null) {
            start = now
            watermark = now
        }
        return span
    }

    fun pending(now: Long): Span? {
        val pkg = active ?: return null
        val end = minOf(start + 45_000L, now)
        return if (end > start) Span(pkg, start, end) else null
    }

    fun close(at: Long): Span? {
        val result = pending(at)
        active = null
        window = null
        watermark = at
        return result
    }
}
