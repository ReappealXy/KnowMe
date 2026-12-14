package com.rexy.knowme.collector

import android.content.Context
import android.util.Log
import com.rexy.knowme.collector.UsageTimeline.Span
import com.rexy.knowme.data.QueueDb
import java.util.concurrent.Executors

/** Serialize local writes away from AccessibilityService's main thread. A read
 * captures the pending tail first, so a write that finishes during the query
 * can only be seen twice (deduplicated by merge), never disappear. */
internal object WindowHistory {
    private val stream = WindowVisits()
    private val pending = mutableListOf<Span>()
    private val worker = Executors.newSingleThreadExecutor()
    private var writing = false

    @Synchronized fun active() = stream.active != null

    @Synchronized
    fun window(ctx: Context, pkg: String?, at: Long, id: Int?, focus: Int?, display: Int) {
        append(ctx, stream.window(pkg,at,id,focus,display))
    }

    @Synchronized
    fun checkpoint(ctx: Context, at: Long, focus: Int?) {
        append(ctx, stream.checkpoint(at,focus))
    }

    @Synchronized
    fun close(ctx: Context, at: Long = System.currentTimeMillis()) {
        append(ctx, stream.close(at))
    }

    private fun append(ctx: Context, span: Span?) {
        if (span != null) pending.add(span)
        if (writing || pending.isEmpty()) return
        writing = true
        val app = ctx.applicationContext
        worker.execute {
            try {
                while (true) {
                    val rows = synchronized(this) {
                        if (pending.isEmpty()) {
                            writing = false
                            return@execute
                        }
                        pending.toList()
                    }
                    QueueDb.get(app).saveWindows(rows)
                    synchronized(this) { pending.subList(0, rows.size).clear() }
                }
            } catch (_: RuntimeException) {
                synchronized(this) { writing = false }
                Log.w("WindowHistory", "Could not save usage intervals, will retry")
            }
        }
    }

    fun read(ctx: Context, from: Long, until: Long): List<Span> {
        val tail = synchronized(this) { pending.toList() + listOfNotNull(stream.pending(until)) }
        return QueueDb.get(ctx).usageWindows(from,until) + tail
    }
}
